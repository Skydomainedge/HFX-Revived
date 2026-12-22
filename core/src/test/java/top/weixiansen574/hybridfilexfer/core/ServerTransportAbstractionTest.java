package top.weixiansen574.hybridfilexfer.core;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.protocol.DataChannelHandshake;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider;
import top.weixiansen574.hybridfilexfer.core.transport.ServerAdmissionReadiness.Event;
import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportListener;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ServerTransportAbstractionTest {
    @Test
    public void completeControlAndDataHandshakeUsesOnlyInjectedAbstractChannels() throws Exception {
        abstractHandshake(false, false, false);
    }

    @Test
    public void timedOutHelloClosesRejectedChannelBeforeValidDataHandoff() throws Exception {
        abstractHandshake(true, false, false);
    }

    @Test
    public void callbackFailureAfterDataAdmissionClosesEveryUnpublishedChannel() throws Exception {
        abstractHandshake(false, true, false);
    }

    @Test
    public void remoteShutdownClosesAbstractListenerAndPublishedConnections() throws Exception {
        abstractHandshake(false, false, true);
    }

    private static void abstractHandshake(boolean timeoutFirst, boolean callbackFailure,
            boolean peerShutdown) throws Exception {
        MemoryListener listener = new MemoryListener();
        MemoryChannel control = new MemoryChannel();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream input = new DataOutputStream(bytes);
        input.write(ProtocolConstants.MAGIC_CONTROL_BYTES);
        input.writeInt(HFXService.VERSION_CODE);
        input.writeInt(ProtocolConstants.CAP_DECOUPLED_DATA_RAILS);
        input.writeUTF("abstract-peer");
        input.write(new byte[ProtocolConstants.NONCE_LENGTH]);
        input.writeByte(1);
        input.writeBoolean(true);
        input.writeInt(1);
        input.writeInt(0);
        input.writeBoolean(true);
        input.writeInt(Directory.FILE_SYSTEM_UNIX);
        input.writeUTF("memory-home");
        if (peerShutdown) input.writeShort(ControllerIdentifiers.SHUTDOWN);
        control.input = ByteBuffer.wrap(bytes.toByteArray());
        MemoryChannel data = new MemoryChannel() {
            @Override public void readFullyWithTimeout(ByteBuffer destination, int timeoutMs) throws IOException {
                DataInputStream response = new DataInputStream(new ByteArrayInputStream(control.output.toByteArray()));
                assertTrue(response.readBoolean());
                assertEquals(HFXService.VERSION_CODE, response.readInt());
                assertEquals(ProtocolConstants.CAP_DECOUPLED_DATA_RAILS, response.readInt());
                assertFalse(response.readBoolean());
                byte[] token = new byte[ProtocolConstants.SESSION_TOKEN_LENGTH];
                response.readFully(token);
                destination.put(DataChannelHandshake.encodeClientHello(token, 0, 0));
            }
        };
        MemoryChannel timeout = new MemoryChannel() {
            @Override public void readFullyWithTimeout(ByteBuffer destination, int timeoutMs)
                    throws IOException {
                throw new SocketTimeoutException("injected hello timeout");
            }
        };
        listener.accepts.add(control);
        if (timeoutFirst) listener.accepts.add(timeout);
        listener.accepts.add(data);
        Callback callback = new Callback() {
            @Override public void onRailAccepted(String name, int rail, int stream, int count) {
                super.onRailAccepted(name, rail, stream, count);
                if (callbackFailure) throw new IllegalStateException("injected callback failure");
            }
        };
        try (TestServer server = new TestServer(new MemoryProvider(listener))) {
            if (callbackFailure) {
                IllegalStateException failure = assertThrows(IllegalStateException.class,
                        () -> serve(server, 0, callback));
                assertEquals("injected callback failure", failure.getMessage());
                assertEquals(0, callback.connected);
                assertEquals(1, callback.aborted);
                assertFalse(listener.isOpen());
                assertFalse(control.isOpen());
                assertFalse(data.isOpen());
                assertTrue(server.connections.isEmpty());
                return;
            }
            serve(server, 0, callback);
            assertEquals(1, callback.started);
            assertEquals(1, callback.accepted);
            assertEquals(1, callback.connected);
            assertEquals(0, callback.aborted);
            assertEquals(1, server.connections.size());
            assertSame(data, server.connections.get(0).channel.getChannel());
            assertEquals(DataChannelHandshake.ACK_OK, data.output.toByteArray()[0]);
            assertEquals("memory-home", server.getRemoteHomeDir());
            assertNull(server.serverSocketChannel);
            assertTrue(control.isOpen());
            assertTrue(data.isOpen());
            assertEquals(12345, server.getBoundPort());
            if (timeoutFirst) assertFalse(timeout.isOpen());
            // EOF and SHUTDOWN must both close the run listener, even though the legacy field is null.
            server.startControlLoop(null);
            assertFalse(listener.isOpen());
            assertFalse(control.isOpen());
            assertFalse(data.isOpen());
            assertEquals(-1, server.getBoundPort());
        }
        assertFalse(listener.isOpen());
        assertFalse(control.isOpen());
        assertFalse(data.isOpen());
    }

    @Test
    public void missingServerCapabilityFailsBeforeAnyListenerOrCallback() throws Exception {
        TransportProvider clientOnly = new TransportProvider() {
            @Override public TransportChannel open() { throw new AssertionError("client fallback"); }
            @Override public TransportChannel adapt(ByteChannel channel) { throw new AssertionError("adoption"); }
            @Override public void configureListener(NetworkChannel listener) { throw new AssertionError("legacy"); }
        };
        TestServer server = new TestServer(clientOnly);
        Callback callback = new Callback();
        try {
            IOException failure = assertThrows(IOException.class, () -> serve(server, 0, callback));
            assertTrue(failure.getMessage().contains("does not support server listeners"));
            assertEquals(-1, server.getBoundPort());
            assertEquals(0, callback.started);
            assertEquals(0, callback.bindFailed);
            assertNull(server.serverSocketChannel);
        } finally {
            server.close();
        }
    }

    @Test
    public void occupiedPortReportsBindFailureAndAllowsFreshStart() throws Exception {
        TestServer server = new TestServer(new NioTransportProvider());
        try (ServerSocketChannel occupied = ServerSocketChannel.open()) {
            occupied.bind(new InetSocketAddress(0));
            Callback callback = new Callback();
            serve(server, ((InetSocketAddress) occupied.getLocalAddress()).getPort(), callback);
            assertEquals(1, callback.bindFailed);
            assertEquals(0, callback.started);
            assertEquals(-1, server.getBoundPort());
            assertTrue(occupied.isOpen());
            // A failed bind must release this generation, without needing close() first.
            Callback fresh = new Callback() {
                @Override public void onServerStarted() { super.onServerStarted(); server.close(); }
            };
            assertThrows(IOException.class, () -> serve(server, 0, fresh));
            assertEquals(1, fresh.started);
        } finally {
            server.close();
        }
    }

    @Test(timeout = 5000)
    public void acceptReturningAfterCancellationIsClosedAndCannotPublish() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MemoryChannel late = new MemoryChannel();
        MemoryListener listener = new MemoryListener() {
            @Override public TransportChannel accept() throws IOException {
                entered.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) throw new IOException("test release timeout");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new IOException(failure);
                }
                return late;
            }
        };
        ServerAdmissionScheduler admission = new ServerAdmissionScheduler(listener);
        AtomicReference<Throwable> result = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try { admission.acceptControl(); result.set(new AssertionError("published cancelled accept")); }
            catch (Throwable expected) { result.set(expected); }
        }, "hfx-admission-late-accept");
        worker.start();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            admission.cancel();
            release.countDown();
            worker.join(3000);
            assertFalse(worker.isAlive());
            assertTrue(result.get() instanceof IOException);
            assertFalse(late.isOpen());
            assertThrows(IOException.class, admission::publishAccepted);
            assertFalse(listener.isOpen());
        } finally {
            release.countDown();
            admission.cancel();
            worker.join(3500);
        }
    }

    @Test(timeout = 6000)
    public void cancellationReleasesBlockingAcceptWithoutPeerAssistance() throws Exception {
        assertCancelledWait(false);
    }

    @Test(timeout = 6000)
    public void cancellationReleasesReadinessWaitAndAllProvisionalPeers() throws Exception {
        assertCancelledWait(true);
    }

    private static void assertCancelledWait(boolean dataWait) throws Exception {
        NioTransportProvider provider = new NioTransportProvider();
        try (TransportListener listener = provider.openListener()) {
            listener.bind(0);
            ServerAdmissionScheduler admission = new ServerAdmissionScheduler(listener);
            SocketChannel peer = null;
            TransportChannel control = null;
            if (dataWait) {
                peer = SocketChannel.open(new InetSocketAddress("127.0.0.1", listener.localPort()));
                control = admission.acceptControl();
                assertEquals(Event.TIMED_OUT, admission.awaitDataAdmission(control, 10));
            }
            TransportChannel waitingControl = control;
            CountDownLatch entered = new CountDownLatch(1);
            AtomicReference<Throwable> result = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                entered.countDown();
                try {
                    if (dataWait) admission.awaitDataAdmission(waitingControl, 10000);
                    else admission.acceptControl();
                    result.set(new AssertionError("cancelled wait returned normally"));
                } catch (Throwable failure) { result.set(failure); }
            }, "hfx-admission-cancel-wait");
            worker.start();
            try {
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                awaitPlatformWait(worker);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3500);
                admission.cancel();
                TimeUnit.NANOSECONDS.timedJoin(worker, Math.max(1, deadline - System.nanoTime()));
                assertFalse(worker.isAlive());
                assertTrue(System.nanoTime() < deadline);
                assertTrue(result.get() instanceof IOException);
                assertFalse(listener.isOpen());
                if (control != null) assertFalse(control.isOpen());
                admission.cancel();
            } finally {
                admission.cancel();
                if (peer != null) peer.close();
                worker.join(3500);
            }
        }
    }

    private static void awaitPlatformWait(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        do {
            for (StackTraceElement frame : worker.getStackTrace()) {
                if (frame.getClassName().startsWith("sun.nio.ch.")
                        && (frame.getMethodName().equals("accept")
                        || frame.getMethodName().equals("select"))) return;
            }
            Thread.sleep(2);
        } while (worker.isAlive() && System.nanoTime() < deadline);
        throw new AssertionError("Worker did not enter platform accept/readiness wait");
    }

    private static void serve(TestServer server, int port, Callback callback) throws IOException {
        server.startServer(port, Collections.singletonList(new ServerNetInterface(
                "memory", InetAddress.getLoopbackAddress(), null)), 16, 16, callback);
    }

    private static class Callback implements ServerHandshakeCallback {
        int started;
        int accepted;
        int connected;
        int aborted;
        int bindFailed;
        @Override public void onBindFailed(int port) { bindFailed++; }
        @Override public void onServerStarted() { started++; }
        @Override public void onRailAccepted(String name, int rail, int stream, int count) { accepted++; }
        @Override public void onAcceptFailed(String name) { throw new AssertionError(name); }
        @Override public void onRemoteOOM() { throw new AssertionError(); }
        @Override public void onLocalOOM(int made, int requested) { throw new AssertionError(); }
        @Override public void onConnectSuccess() { connected++; }
        @Override public void onHandshakeAborted(String reason) { aborted++; }
    }

    private static final class TestServer extends AbstractHFXServer implements AutoCloseable {
        TestServer(TransportProvider provider) { super(provider); }
        @Override protected ByteBuffer createBuffer(int size) { return ByteBuffer.allocate(size); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> b, int count) {
            throw new AssertionError();
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> b,
                List<RemoteFile> f, Directory local, Directory remote, int count) {
            throw new AssertionError();
        }
    }

    private static final class MemoryProvider implements TransportProvider {
        private final TransportListener listener;
        MemoryProvider(TransportListener listener) { this.listener = listener; }
        @Override public TransportListener openListener() { return listener; }
        @Override public TransportChannel open() { throw new AssertionError("client fallback"); }
        @Override public TransportChannel adapt(ByteChannel channel) {
            return channel instanceof TransportChannel transport ? transport : null;
        }
        @Override public void configureListener(NetworkChannel channel) { throw new AssertionError("legacy"); }
    }

    private static class MemoryListener implements TransportListener {
        final Queue<TransportChannel> accepts = new ArrayDeque<>();
        volatile boolean open = true;
        @Override public void bind(int port) { }
        @Override public int localPort() { return 12345; }
        @Override public boolean isOpen() { return open; }
        @Override public TransportChannel accept() throws IOException {
            if (!open || accepts.isEmpty()) throw new IOException("closed or empty");
            return accepts.remove();
        }
        @Override public Event awaitAdmission(TransportChannel control, long timeoutMs) {
            return accepts.isEmpty() ? Event.CONTROL_READY : Event.LISTENER_READY;
        }
        @Override public void close() { open = false; }
    }

    private static class MemoryChannel implements TransportChannel {
        ByteBuffer input = ByteBuffer.allocate(0);
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        volatile boolean open = true;
        @Override public int read(ByteBuffer destination) throws IOException {
            if (!open) throw new IOException("closed");
            if (!input.hasRemaining()) return -1;
            int count = Math.min(destination.remaining(), input.remaining());
            for (int i = 0; i < count; i++) destination.put(input.get());
            return count;
        }
        @Override public int write(ByteBuffer source) throws IOException {
            if (!open) throw new IOException("closed");
            int count = source.remaining();
            while (source.hasRemaining()) output.write(source.get());
            return count;
        }
        @Override public long write(ByteBuffer[] sources, int offset, int length) throws IOException {
            long count = 0;
            for (int i = offset; i < offset + length; i++) count += write(sources[i]);
            return count;
        }
        @Override public long write(ByteBuffer[] sources) throws IOException { return write(sources, 0, sources.length); }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
        @Override public void closeAbortively() { close(); }
        @Override public void bind(InetAddress address) { throw new AssertionError(); }
        @Override public void connect(InetAddress address, int port, int timeoutMs) { throw new AssertionError(); }
        @Override public void readFullyWithTimeout(ByteBuffer destination, int timeoutMs) throws IOException {
            while (destination.hasRemaining()) if (read(destination) < 0) throw new EOFException();
        }
        @Override public ReadWait openReadWait() {
            return new ReadWait() {
                @Override public boolean await(long timeoutMs) { return true; }
                @Override public int read(ByteBuffer destination) throws IOException {
                    return MemoryChannel.this.read(destination);
                }
                @Override public void wakeup() { }
                @Override public void close() { }
            };
        }
        @Override public void awaitPeerClose(int timeoutMs) { throw new AssertionError(); }
    }
}
