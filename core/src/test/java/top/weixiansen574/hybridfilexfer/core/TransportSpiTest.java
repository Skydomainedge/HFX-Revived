package top.weixiansen574.hybridfilexfer.core;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import top.weixiansen574.hybridfilexfer.core.protocol.DataChannelHandshake;
import top.weixiansen574.hybridfilexfer.core.transport.DataChannelRegistration;
import top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider;
import top.weixiansen574.hybridfilexfer.core.transport.ServerAdmissionReadiness;
import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;
import top.weixiansen574.hybridfilexfer.core.transport.nio.NioTransportAdapter;
import top.weixiansen574.nio.DataByteChannel;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class TransportSpiTest {
    private static final byte[] TOKEN = new byte[16];

    @Test
    public void helloCodecHasExactGoldenWireBytesAndUnsignedFields() throws Exception {
        byte[] expected = new byte[23];
        expected[0] = 'H'; expected[1] = 'F'; expected[2] = 'X'; expected[3] = 'D';
        expected[20] = (byte) 0xab; expected[21] = (byte) 0xcd; expected[22] = (byte) 0xfe;
        ByteBuffer encoded = DataChannelHandshake.encodeClientHello(TOKEN, 0xabcd, 0xfe);
        assertArrayEquals(expected, encoded.array());
        DataChannelHandshake.DataHello decoded = DataChannelHandshake.decodeClientHello(encoded);
        assertArrayEquals(TOKEN, decoded.sessionToken);
        assertEquals(0xabcd, decoded.railId);
        assertEquals(0xfe, decoded.streamIndex);
        assertFalse(encoded.hasRemaining());
    }

    @Test
    public void codecRejectsTruncationAndBadMagicInMemory() {
        assertThrows(IOException.class, () -> DataChannelHandshake.decodeClientHello(ByteBuffer.allocate(22)));
        assertThrows(IOException.class, () -> DataChannelHandshake.decodeClientHello(ByteBuffer.allocate(23)));
        assertThrows(IllegalArgumentException.class, () -> DataChannelHandshake.encodeClientHello(new byte[15], 0, 0));
    }

    @Test
    public void registrationUsesOnlyInjectedMemoryTransportWithShortWrites() throws Exception {
        MemoryTransport channel = new MemoryTransport(new byte[]{DataChannelHandshake.ACK_OK});
        DataChannelRegistration.writeClientHelloAndAwaitAck(channel, TOKEN, 2, 3, 321);
        assertArrayEquals(DataChannelHandshake.encodeClientHello(TOKEN, 2, 3).array(), channel.sent.toByteArray());
        assertEquals(321, channel.lastTimeout);
        assertTrue(channel.writes > 1);
        assertTrue(channel.isOpen());
    }

    @Test
    public void registrationServerReadsShortChunksAndWritesExistingAck() throws Exception {
        MemoryTransport channel = new MemoryTransport(DataChannelHandshake.encodeClientHello(TOKEN, 5, 7).array());
        DataChannelHandshake.DataHello hello = DataChannelRegistration.readClientHelloWithTimeout(channel, 456);
        assertEquals(5, hello.railId);
        assertEquals(7, hello.streamIndex);
        assertTrue(channel.reads > 1);
        DataChannelRegistration.writeServerAck(channel, true);
        DataChannelRegistration.writeServerAck(channel, false);
        assertArrayEquals(new byte[]{1, 0}, channel.sent.toByteArray());
        assertTrue(channel.isOpen());
    }

    @Test
    public void registrationPropagatesEofAndRejectionWithoutStealingCloseOwnership() {
        MemoryTransport eof = new MemoryTransport(new byte[0]);
        assertThrows(EOFException.class,
                () -> DataChannelRegistration.writeClientHelloAndAwaitAck(eof, TOKEN, 0, 0, 200));
        MemoryTransport rejected = new MemoryTransport(new byte[]{0});
        assertThrows(IOException.class,
                () -> DataChannelRegistration.writeClientHelloAndAwaitAck(rejected, TOKEN, 0, 0, 200));
        assertTrue(eof.isOpen());
        assertTrue(rejected.isOpen());
    }

    @Test(timeout = 3500)
    public void nioTimeoutAndEofRestoreBlockingAndKeepCallerOwnership() throws Exception {
        try (Pair pair = new Pair()) {
            assertThrows(SocketTimeoutException.class,
                    () -> pair.channel.readFullyWithTimeout(ByteBuffer.allocate(1), 100));
            assertTrue(pair.raw.isBlocking());
            assertTrue(pair.channel.isOpen());
            pair.peer.close();
            assertThrows(EOFException.class,
                    () -> pair.channel.readFullyWithTimeout(ByteBuffer.allocate(1), 500));
            assertTrue(pair.raw.isBlocking());
        }
    }

    @Test
    public void legacyDiagnosticOriginDoesNotReplaceActualTransportDelegate() throws Exception {
        try (Pair pair = new Pair()) {
            DataByteChannel wrapper = pair.channel.dataChannel();
            assertEquals(pair.raw, wrapper.getOrigin());
            assertEquals(pair.channel, wrapper.getChannel());
            wrapper.writeFully(new ByteBuffer[]{ByteBuffer.wrap(new byte[]{7}), ByteBuffer.wrap(new byte[]{8})});
            ByteBuffer bytes = ByteBuffer.allocate(2);
            new DataByteChannel(pair.peer).readFully(bytes);
            assertArrayEquals(new byte[]{7, 8}, bytes.array());
        }
    }

    @Test(timeout = 3500)
    public void nioInterruptedHandshakeExitsWithinBudgetWithoutClearingInterrupt() throws Exception {
        try (Pair pair = new Pair()) {
            AtomicReference<Throwable> result = new AtomicReference<>();
            CountDownLatch entered = new CountDownLatch(1);
            Thread worker = new Thread(() -> {
                entered.countDown();
                try {
                    pair.channel.readFullyWithTimeout(ByteBuffer.allocate(1), 10000);
                } catch (Throwable error) {
                    result.set(error);
                    assertTrue(Thread.currentThread().isInterrupted());
                }
            }, "hfx-spi-interrupt-test");
            worker.setDaemon(true);
            worker.start();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(1500);
            assertFalse(worker.isAlive());
            assertTrue(String.valueOf(result.get()), result.get() instanceof InterruptedIOException);
        }
    }

    @Test(timeout = 3500)
    public void abortiveCloseReleasesBlockedReaderWithinBudget() throws Exception {
        try (Pair pair = new Pair()) {
            AtomicReference<Throwable> result = new AtomicReference<>();
            CountDownLatch entered = new CountDownLatch(1);
            Thread worker = new Thread(() -> {
                entered.countDown();
                try {
                    pair.channel.read(ByteBuffer.allocate(1));
                } catch (Throwable error) {
                    result.set(error);
                }
            }, "hfx-spi-close-test");
            worker.setDaemon(true);
            worker.start();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            pair.channel.closeAbortively();
            worker.join(1500);
            assertFalse(worker.isAlive());
            assertFalse(pair.channel.isOpen());
            assertNotNull(result.get());
            pair.channel.closeAbortively();
        }
    }

    @Test
    public void transferConnectionUsesInjectedProviderForAbortiveAdaptation() throws Exception {
        NioTransportProvider nio = new NioTransportProvider();
        AtomicReference<java.nio.channels.ByteChannel> adapted = new AtomicReference<>();
        TransportProvider custom = new TransportProvider() {
            @Override public TransportChannel open() throws IOException { return nio.open(); }
            @Override public TransportChannel adapt(java.nio.channels.ByteChannel channel) {
                adapted.set(channel);
                return nio.adapt(channel);
            }
            @Override public void configureListener(java.nio.channels.NetworkChannel listener) {
                nio.configureListener(listener);
            }
        };
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (SocketChannel raw = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel peer = listener.accept()) {
                TransferConnection connection = new TransferConnection(0, 0, "test",
                        top.weixiansen574.hybridfilexfer.core.protocol.RailType.WIFI,
                        new DataByteChannel(raw), custom);
                connection.closeAbortively();
                assertEquals(raw, adapted.get());
                assertFalse(raw.isOpen());
            }
        }
    }

    @Test(timeout = 3500)
    public void readinessWakeupRestoresBlockingAndWaitCloseDoesNotCloseConnection() throws Exception {
        try (Pair pair = new Pair(); TransportChannel.ReadWait wait = pair.channel.openReadWait()) {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch entered = new CountDownLatch(1);
            Thread worker = new Thread(() -> {
                entered.countDown();
                try {
                    assertFalse(wait.await(10000));
                } catch (Throwable error) {
                    failure.set(error);
                }
            }, "hfx-spi-wakeup-test");
            worker.setDaemon(true);
            worker.start();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            wait.wakeup();
            worker.join(1500);
            assertFalse(worker.isAlive());
            assertEquals(null, failure.get());
            assertTrue(pair.raw.isBlocking());
            wait.close();
            assertTrue(pair.channel.isOpen());
            pair.channel.write(ByteBuffer.wrap(new byte[]{42}));
            assertEquals(1, pair.peer.read(ByteBuffer.allocate(1)));
        }
    }

    @Test(timeout = 3500)
    public void serverAdmissionSchedulerReportsDataAndControlReadinessAndRestoresBlocking() throws Exception {
        NioTransportProvider provider = new NioTransportProvider();
        try (Pair pair = new Pair();
             ServerSocketChannel listener = ServerSocketChannel.open();
             SocketChannel dataClient = SocketChannel.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            dataClient.connect(listener.getLocalAddress());
            pair.peer.write(ByteBuffer.wrap(new byte[]{1}));
            assertEquals(ServerAdmissionReadiness.Event.CONTROL_READY,
                    provider.awaitServerAdmission(listener, pair.raw, 500));
            assertTrue(listener.isBlocking());
            assertTrue(pair.raw.isBlocking());

            assertEquals(1, pair.raw.read(ByteBuffer.allocate(1)));
            assertEquals(ServerAdmissionReadiness.Event.LISTENER_READY,
                    provider.awaitServerAdmission(listener, pair.raw, 500));
            assertTrue(listener.isBlocking());
            assertTrue(pair.raw.isBlocking());
        }
    }

    @Test
    public void nioCompatibilityFacadeDelegatesToIsolatedSameModuleImplementation() throws Exception {
        assertEquals("top.weixiansen574.hybridfilexfer.core.transport",
                NioTransportProvider.class.getPackage().getName());
        assertEquals("top.weixiansen574.hybridfilexfer.core.transport.nio",
                NioTransportAdapter.class.getPackage().getName());
        assertTrue(TransportProvider.class.isAssignableFrom(NioTransportProvider.class));
        assertTrue(ServerAdmissionReadiness.class.isAssignableFrom(NioTransportProvider.class));
        assertEquals(NioTransportAdapter.class,
                NioTransportProvider.class.getDeclaredField("delegate").getType());
        assertEquals(4 * 1024 * 1024, top.weixiansen574.hybridfilexfer.core.transport.SocketTuner.DEFAULT_SOCKET_BUFFER_SIZE);
    }

    @Test
    public void serverOrchestratorAndCompatibilityFacadeDoNotContainNioSelectorImplementation() throws Exception {
        String serverBytecode = classFileSymbols(AbstractHFXServer.class);
        String facadeBytecode = classFileSymbols(NioTransportProvider.class);
        assertFalse(serverBytecode.contains("java/nio/channels/Selector"));
        assertFalse(serverBytecode.contains("java/nio/channels/SelectionKey"));
        assertFalse(facadeBytecode.contains("java/nio/channels/Selector"));
        assertFalse(facadeBytecode.contains("java/nio/channels/SelectionKey"));
        assertFalse(facadeBytecode.contains("java/nio/channels/SocketChannel"));
    }

    private static String classFileSymbols(Class<?> type) throws IOException {
        String resource = type.getSimpleName() + ".class";
        try (InputStream input = type.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IOException("Missing class resource: " + resource);
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                bytes.write(buffer, 0, count);
            }
            return new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.ISO_8859_1);
        }
    }

    private static final class Pair implements AutoCloseable {
        final SocketChannel raw;
        final SocketChannel peer;
        final TransportChannel channel;

        Pair() throws Exception {
            try (ServerSocketChannel listener = ServerSocketChannel.open()) {
                listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                raw = SocketChannel.open(listener.getLocalAddress());
                peer = listener.accept();
            }
            channel = new NioTransportProvider().adapt(raw);
        }

        @Override
        public void close() throws Exception {
            raw.close();
            peer.close();
        }
    }

    private static final class MemoryTransport implements TransportChannel {
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final ByteBuffer incoming;
        boolean open = true;
        int reads;
        int writes;
        int lastTimeout;

        MemoryTransport(byte[] incoming) { this.incoming = ByteBuffer.wrap(incoming); }
        @Override public void bind(InetAddress address) { throw new AssertionError("No platform bind"); }
        @Override public void connect(InetAddress address, int port, int timeoutMs) { throw new AssertionError("No platform connect"); }
        @Override public ReadWait openReadWait() { throw new AssertionError("No platform readiness"); }
        @Override public void awaitPeerClose(int timeoutMs) { throw new AssertionError("No platform close wait"); }
        @Override public void closeAbortively() { open = false; }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }

        @Override
        public int read(ByteBuffer destination) {
            reads++;
            if (!incoming.hasRemaining()) { return -1; }
            int count = Math.min(3, Math.min(destination.remaining(), incoming.remaining()));
            for (int i = 0; i < count; i++) { destination.put(incoming.get()); }
            return count;
        }

        @Override
        public int write(ByteBuffer source) {
            writes++;
            int count = Math.min(2, source.remaining());
            for (int i = 0; i < count; i++) { sent.write(source.get()); }
            return count;
        }

        @Override
        public long write(ByteBuffer[] sources, int offset, int length) {
            for (int i = offset; i < offset + length; i++) {
                if (sources[i].hasRemaining()) { return write(sources[i]); }
            }
            return 0;
        }

        @Override public long write(ByteBuffer[] sources) { return write(sources, 0, sources.length); }

        @Override
        public void readFullyWithTimeout(ByteBuffer destination, int timeoutMs) throws IOException {
            lastTimeout = timeoutMs;
            new DataByteChannel(this).readFully(destination);
        }
    }
}
