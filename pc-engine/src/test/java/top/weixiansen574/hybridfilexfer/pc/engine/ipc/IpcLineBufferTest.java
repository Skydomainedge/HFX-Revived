package top.weixiansen574.hybridfilexfer.pc.engine.ipc;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.channels.spi.SelectorProvider;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class IpcLineBufferTest {
    @Test
    public void fragmentedUtf8CrLfEmptyAndEofPreserveEachTransportContract() throws Exception {
        String text = "\nalpha\r\n汉字😀\nlast\r";
        for (int chunk : new int[]{1, 2, 3, 7, 8192}) {
            try (MemoryChannel channel = new MemoryChannel(text, chunk)) {
                LocalSocketIpcTransport.ChannelLineReader socket = new LocalSocketIpcTransport.ChannelLineReader(channel, 1024);
                assertEquals("", socket.readLine());
                assertEquals("alpha", socket.readLine());
                assertEquals("汉字😀", socket.readLine());
                assertEquals("last\r", socket.readLine()); // Legacy socket EOF retains CR.
                assertNull(socket.readLine());
                assertNull(socket.readLine());
            }
            StdioIpcTransport.BoundedLineReader stdio = stdio(text, chunk, 1024);
            assertOutcome(stdio.readLine(), "", false, true, false);
            assertOutcome(stdio.readLine(), "alpha", false, true, false);
            assertOutcome(stdio.readLine(), "汉字😀", false, true, false);
            assertOutcome(stdio.readLine(), "last", true, true, false);
            assertOutcome(stdio.readLine(), null, true, false, false);
        }
    }

    @Test
    public void limitCountsBytesIncludingCrAndOverflowDrainsOnlyTheCurrentFrame() throws Exception {
        for (int length : new int[]{1023, 1024, 1025, 8191, 8192, 8193, 131072, 131073}) {
            for (String end : new String[]{"\n", "\r\n", ""}) {
                String payload = "x".repeat(length);
                boolean overflow = length + (end.equals("\r\n") ? 1 : 0) > 1024;
                String data = payload + end + (end.isEmpty() ? "" : "ok\n");
                for (int chunk : new int[]{3, 8192}) {
                    try (MemoryChannel channel = new MemoryChannel(data, chunk)) {
                        LocalSocketIpcTransport.ChannelLineReader reader = new LocalSocketIpcTransport.ChannelLineReader(channel, 1024);
                        if (overflow) {
                            try { reader.readLine(); fail("oversized socket frame accepted"); }
                            catch (LocalSocketIpcTransport.FrameTooLargeException expected) { }
                        } else assertEquals(payload, reader.readLine());
                        assertEquals(end.isEmpty() ? null : "ok", reader.readLine());
                        assertNull(reader.readLine());
                    }
                    StdioIpcTransport.BoundedLineReader reader = stdio(data, chunk, 1024);
                    assertOutcome(reader.readLine(), overflow ? null : payload, end.isEmpty(), true, overflow);
                    if (!end.isEmpty()) assertOutcome(reader.readLine(), "ok", false, true, false);
                    assertOutcome(reader.readLine(), null, true, false, false);
                }
            }
        }
    }

    @Test
    public void multiByteUtf8AtTheByteLimitMatchesLegacyReplacementBehavior() throws Exception {
        for (String payload : new String[]{"é".repeat(512), "é".repeat(513), "x".repeat(1023) + "\uD800"}) {
            byte[] raw = payload.getBytes(StandardCharsets.UTF_8);
            String decoded = new String(raw, StandardCharsets.UTF_8);
            StdioIpcTransport.BoundedLineReader reader = stdio(payload + "\nnext\n", 1, 1024);
            assertOutcome(reader.readLine(), raw.length > 1024 ? null : decoded, false, true, raw.length > 1024);
            assertEquals("next", reader.readLine().line);
        }
    }

    @Test
    public void consecutiveOversizedFramesDoNotConsumeTheFollowingRequest() throws Exception {
        String bad = "x".repeat(131073);
        StdioIpcTransport.BoundedLineReader reader = stdio(bad + "\n" + bad + "\r\nnext", 8192, 131072);
        assertTrue(reader.readLine().tooLarge);
        assertTrue(reader.readLine().tooLarge);
        assertOutcome(reader.readLine(), "next", true, true, false);
    }

    @Test
    public void refillFailurePropagatesTheOriginalException() throws Exception {
        IOException failure = new IOException("injected");
        InputStream input = new InputStream() {
            @Override public int read() throws IOException { throw failure; }
            @Override public int read(byte[] b, int off, int len) throws IOException { throw failure; }
        };
        try { new StdioIpcTransport.BoundedLineReader(input, 1024).readLine(); fail(); }
        catch (IOException actual) { assertSame(failure, actual); }
    }

    @Test
    public void zeroByteStreamRefillRetainsThePreviousBufferedInputStreamEofBehavior() throws Exception {
        InputStream input = new InputStream() {
            @Override public int read() { return -1; }
            @Override public int read(byte[] b, int off, int len) { return 0; }
        };
        assertOutcome(new StdioIpcTransport.BoundedLineReader(input, 1024).readLine(), null, true, false, false);
    }

    @Test
    public void socketReaderStillSupportsShortAndTransientZeroReads() throws Exception {
        try (MemoryChannel channel = new MemoryChannel("hello\r\nnext", 2)) {
            channel.zeros = 2;
            LocalSocketIpcTransport.ChannelLineReader reader = new LocalSocketIpcTransport.ChannelLineReader(channel);
            assertEquals("hello", reader.readLine());
            assertEquals("next", reader.readLine());
            assertNull(reader.readLine());
        }
    }

    @Test
    public void shortWritesAndConcurrentResponsesRemainSerialized() throws Exception {
        try (MemoryChannel channel = new MemoryChannel("", 3)) {
            Object lock = new Object();
            ExecutorService workers = Executors.newFixedThreadPool(4);
            Set<String> expected = new HashSet<>();
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 80; i++) {
                    String line = "line-" + i + "汉字";
                    expected.add(line);
                    futures.add(workers.submit(() -> {
                        LocalSocketIpcTransport.writeNdjsonLine(channel, lock, line);
                        return null;
                    }));
                }
                for (Future<?> future : futures) future.get(3, TimeUnit.SECONDS);
            } finally {
                workers.shutdownNow();
                assertTrue(workers.awaitTermination(3500, TimeUnit.MILLISECONDS));
            }
            String[] lines = channel.written.toString(StandardCharsets.UTF_8).split("\n");
            assertEquals(80, lines.length);
            assertEquals(expected, new HashSet<>(List.of(lines)));
        }
    }

    @Test
    public void realBlockingSocketReadStillUnblocksOnCloseAndInterrupt() throws Exception {
        for (boolean interrupt : new boolean[]{false, true}) {
            try (ServerSocketChannel listener = ServerSocketChannel.open()) {
                listener.bind(new InetSocketAddress("127.0.0.1", 0));
                try (SocketChannel peer = SocketChannel.open(listener.getLocalAddress()); SocketChannel input = listener.accept()) {
                    CountDownLatch entered = new CountDownLatch(1);
                    AtomicReference<Throwable> failure = new AtomicReference<>();
                    Thread worker = new Thread(() -> {
                        entered.countDown();
                        try { new LocalSocketIpcTransport.ChannelLineReader(input).readLine(); }
                        catch (Throwable actual) { failure.set(actual); }
                    }, "pr5-ipc-blocking-read");
                    worker.start();
                    try {
                        assertTrue(entered.await(3, TimeUnit.SECONDS));
                        if (interrupt) worker.interrupt(); else input.close();
                        worker.join(3000);
                        assertFalse(worker.isAlive());
                        assertTrue(failure.get() instanceof IOException);
                        if (interrupt) assertTrue(failure.get() instanceof ClosedByInterruptException);
                    } finally {
                        input.close();
                        worker.interrupt();
                        worker.join(3500);
                        assertFalse(worker.isAlive());
                    }
                }
            }
        }
    }

    private static StdioIpcTransport.BoundedLineReader stdio(String text, int chunk, int max) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new StdioIpcTransport.BoundedLineReader(new ByteArrayInputStream(bytes) {
            @Override public synchronized int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(chunk, len)); }
        }, max);
    }

    private static void assertOutcome(StdioIpcTransport.BoundedLineOutcome actual, String line, boolean eof, boolean data, boolean large) {
        assertEquals(line, actual.line);
        assertEquals(eof, actual.eof);
        assertEquals(data, actual.hasData);
        assertEquals(large, actual.tooLarge);
    }

    static final class MemoryChannel extends SocketChannel {
        private final ByteBuffer input;
        private final int chunk;
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        int zeros;
        MemoryChannel(String text, int chunk) { super(SelectorProvider.provider()); input = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)); this.chunk = chunk; }
        @Override public int read(ByteBuffer dst) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            if (zeros-- > 0) return 0;
            if (!input.hasRemaining()) return -1;
            int n = Math.min(chunk, Math.min(dst.remaining(), input.remaining()));
            for (int i = 0; i < n; i++) dst.put(input.get());
            return n;
        }
        @Override public int write(ByteBuffer src) { int n = Math.min(chunk, src.remaining()); for (int i = 0; i < n; i++) written.write(src.get()); return n; }
        @Override public long read(ByteBuffer[] dsts, int o, int l) { throw new UnsupportedOperationException(); }
        @Override public long write(ByteBuffer[] srcs, int o, int l) { throw new UnsupportedOperationException(); }
        @Override public SocketChannel bind(SocketAddress a) { return this; }
        @Override public <T> SocketChannel setOption(SocketOption<T> n, T v) { return this; }
        @Override public <T> T getOption(SocketOption<T> n) { throw new UnsupportedOperationException(); }
        @Override public Set<SocketOption<?>> supportedOptions() { return Collections.emptySet(); }
        @Override public SocketChannel shutdownInput() { return this; }
        @Override public SocketChannel shutdownOutput() { return this; }
        @Override public Socket socket() { throw new UnsupportedOperationException(); }
        @Override public boolean isConnected() { return true; }
        @Override public boolean isConnectionPending() { return false; }
        @Override public boolean connect(SocketAddress a) { return true; }
        @Override public boolean finishConnect() { return true; }
        @Override public SocketAddress getRemoteAddress() { throw new UnsupportedOperationException(); }
        @Override public SocketAddress getLocalAddress() { throw new UnsupportedOperationException(); }
        @Override protected void implCloseSelectableChannel() { }
        @Override protected void implConfigureBlocking(boolean b) { }
    }
}
