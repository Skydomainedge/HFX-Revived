package top.weixiansen574.hybridfilexfer.core;

import org.junit.Test;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.core.protocol.RailType;
import top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ServerHandshakeShutdownTest {
    private static final long BUDGET_NS = TimeUnit.MILLISECONDS.toNanos(3500);

    @Test
    public void closeStillCleansServiceResourcesWithoutAHandshakeRun() {
        TestServer server = new TestServer();
        server.buffers.add(ByteBuffer.allocate(4));
        server.close();
        assertTrue(server.buffers.isEmpty());
        server.close();
    }

    @Test(timeout = 15000)
    public void closeUnblocksUnpublishedControlRead() throws Exception {
        try (Fixture f = new Fixture()) {
            Socket control = f.peer();
            control.getOutputStream().write(new byte[] {'H', 'F', 'X'});
            awaitFrame(f.worker, "readFully");
            f.closeAndAssertQuiet(control);
        }
    }

    @Test(timeout = 15000)
    public void closeUnblocksUnpublishedDataHelloRead() throws Exception {
        assertDataHelloClose(false);
    }

    @Test(timeout = 15000)
    public void closeUnblocksDecoupledDataHelloRead() throws Exception {
        assertDataHelloClose(true);
    }

    private static void assertDataHelloClose(boolean decoupled) throws Exception {
        try (Fixture f = new Fixture()) {
            Socket control = f.peer();
            beginHandshake(control, decoupled);
            Socket data = f.peer();
            data.getOutputStream().write(new byte[] {'H', 'F', 'X'});
            awaitFrame(f.worker, "readClientHelloWithTimeout");
            f.closeAndAssertQuiet(control, data);
        }
    }

    @Test(timeout = 15000)
    public void normalHandshakePublishesControlUntilExplicitClose() throws Exception {
        try (Fixture f = new Fixture()) {
            Socket control = f.peer();
            beginHandshake(control, true);
            DataOutputStream out = new DataOutputStream(control.getOutputStream());
            DataInputStream in = new DataInputStream(control.getInputStream());
            commitWithoutData(out);
            assertTrue(in.readBoolean());
            assertEquals(0, in.readInt());
            out.writeBoolean(true);
            out.flush();
            assertTrue(in.readBoolean());
            out.writeInt(0);
            out.writeUTF("loopback-home");
            out.flush();
            f.worker.join(3000);
            assertFalse(f.worker.isAlive());
            assertTrue(f.server.ctChannel.isOpen());
            assertEquals("loopback-home", f.server.getRemoteHomeDir());
            assertEquals(1, f.successes.get());
            f.closeAndAssertQuiet(1, control);
            f.server.close();
        }
    }

    @Test(timeout = 15000)
    public void closeUnblocksControlAfterDataPhase() throws Exception {
        try (Fixture f = new Fixture()) {
            Socket control = f.peer();
            beginHandshake(control, true);
            DataOutputStream out = new DataOutputStream(control.getOutputStream());
            out.writeBoolean(true);
            out.flush();
            awaitFrame(f.worker, "readInt");
            f.closeAndAssertQuiet(control);
        }
    }

    @Test(timeout = 15000)
    public void repeatedCloseAllowsFreshGeneration() throws Exception {
        try (Fixture f = new Fixture()) {
            Socket old = f.peer();
            awaitFrame(f.worker, "readFully");
            Thread closer = new Thread(f.server::close, "hfx-concurrent-closer");
            closer.start();
            f.server.close();
            closer.join(3500);
            assertFalse(closer.isAlive());
            f.worker.join(3500);
            assertFalse(f.worker.isAlive());
            assertPeerClosed(old);
            f.start();
            Socket fresh = f.peer();
            awaitFrame(f.worker, "readFully");
            assertTrue(f.worker.isAlive());
            assertEquals(0, fresh.getInputStream().available());
            f.closeAndAssertQuiet(fresh);
            assertEquals(2, f.aborts.get());
        }
    }

    @Test(timeout = 15000)
    public void restartIsRejectedUntilPreviousHandshakeCleanupFinishes() throws Exception {
        CountDownLatch cleanupEntered = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        try (Fixture f = new Fixture(() -> {
            cleanupEntered.countDown();
            try {
                assertTrue(releaseCleanup.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        })) {
            Socket old = f.peer();
            awaitFrame(f.worker, "readFully");
            Thread closer = new Thread(f.server::close, "hfx-close-before-restart");
            closer.start();
            try {
                assertTrue(cleanupEntered.await(2, TimeUnit.SECONDS));
                try {
                    f.serve();
                    fail("restart must not overlap the previous worker's cleanup");
                } catch (IOException expected) {
                    assertEquals("Server is already running or shutting down", expected.getMessage());
                }
            } finally {
                releaseCleanup.countDown();
                closer.join(3500);
            }
            assertFalse(closer.isAlive());
            assertPeerClosed(old);
            f.start();
            Socket fresh = f.peer();
            awaitFrame(f.worker, "readFully");
            f.closeAndAssertQuiet(fresh);
        } finally {
            releaseCleanup.countDown();
        }
    }

    private static void commitWithoutData(DataOutputStream out) throws Exception {
        out.writeBoolean(true);
        out.writeInt(0);
        out.writeInt(1);
        out.writeInt(0);
        out.writeUTF("loopback");
        out.writeUTF("unavailable");
        out.writeUTF("test has no data rail");
        out.flush();
    }

    private static boolean assertPeerClosed(Socket peer) throws Exception {
        try {
            assertEquals("owned socket must be reclaimed before fixture cleanup", -1, peer.getInputStream().read());
            return false;
        } catch (SocketException reset) {
            // Closing a socket with unread inbound bytes can send TCP RST instead of FIN.
            assertTrue("unexpected socket error: " + reset, reset.getMessage() != null
                    && reset.getMessage().contains("reset"));
            return true;
        }
    }

    private static void beginHandshake(Socket control, boolean decoupled) throws Exception {
        DataOutputStream out = new DataOutputStream(control.getOutputStream());
        out.write(ProtocolConstants.MAGIC_CONTROL_BYTES);
        out.writeInt(HFXService.VERSION_CODE);
        out.writeInt(decoupled ? ProtocolConstants.ALL_V4_5_CAPS : 0);
        out.writeUTF("shutdown-loopback");
        out.write(new byte[ProtocolConstants.NONCE_LENGTH]);
        out.writeByte(1);
        out.flush();
        DataInputStream in = new DataInputStream(control.getInputStream());
        assertTrue(in.readBoolean());
        assertEquals(HFXService.VERSION_CODE, in.readInt());
        in.readInt();
        assertFalse(in.readBoolean());
        // Production session bytes remain opaque; no value is retained or reused.
        in.readFully(new byte[ProtocolConstants.SESSION_TOKEN_LENGTH]);
        in.readInt();
        assertEquals(1, in.readInt());
        assertEquals("loopback", in.readUTF());
        in.readByte();
        in.readByte();
        in.readFully(new byte[in.readUnsignedByte()]);
        in.readFully(new byte[in.readUnsignedByte()]);
    }

    private static void awaitFrame(Thread worker, String method) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            for (StackTraceElement frame : worker.getStackTrace()) {
                if (frame.getMethodName().equals(method)) {
                    return;
                }
            }
            Thread.sleep(5);
        } while (worker.isAlive() && System.nanoTime() < deadline);
        fail("Missing production read frame: " + method);
    }

    private static final class Fixture implements AutoCloseable {
        final TestServer server = new TestServer();
        CountDownLatch listening;
        final AtomicInteger successes = new AtomicInteger();
        final AtomicInteger aborts = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final java.util.ArrayList<Socket> peers = new java.util.ArrayList<>();
        final Runnable beforeAbort;
        Thread worker;

        Fixture() throws Exception {
            this(() -> {});
        }

        Fixture(Runnable beforeAbort) throws Exception {
            this.beforeAbort = beforeAbort;
            start();
        }

        void start() throws Exception {
            listening = new CountDownLatch(1);
            worker = new Thread(() -> {
                try {
                    serve();
                } catch (IOException expectedOnShutdown) {
                    if (server.getBoundPort() != -1) failure.set(expectedOnShutdown);
                } catch (Throwable e) {
                    failure.set(e);
                }
            }, "hfx-shutdown-test-server");
            worker.start();
            assertTrue(listening.await(3, TimeUnit.SECONDS));
        }

        void serve() throws IOException {
            server.startServer(0, Collections.singletonList(new ServerNetInterface(
                            "loopback", InetAddress.getByName("127.0.0.1"), null, RailType.ETH, 1)),
                            0, 0, new ServerHandshakeCallback() {
                                @Override public void onBindFailed(int port) { failure.set(new AssertionError("bind")); }
                                @Override public void onServerStarted() { listening.countDown(); }
                                @Override public void onRailAccepted(String n, int r, int s, int count) {}
                                @Override public void onAcceptFailed(String name) {}
                                @Override public void onRemoteOOM() {}
                                @Override public void onLocalOOM(int made, int requested) {}
                                @Override public void onConnectSuccess() { successes.incrementAndGet(); }
                                @Override public void onHandshakeAborted(String reason) {
                                    beforeAbort.run();
                                    aborts.incrementAndGet();
                                }
                            });
        }

        Socket peer() throws Exception {
            Socket peer = new Socket("127.0.0.1", server.getBoundPort());
            peer.setSoTimeout(3000);
            peers.add(peer);
            return peer;
        }

        void closeAndAssertQuiet(Socket... ownedPeers) throws Exception {
            closeAndAssertQuiet(0, ownedPeers);
        }

        void closeAndAssertQuiet(int expectedSuccess, Socket... ownedPeers) throws Exception {
            int expectedAborts = aborts.get() + (expectedSuccess == 0 ? 1 : 0);
            long started = System.nanoTime();
            long deadline = started + BUDGET_NS;
            server.close();
            long apiNs = System.nanoTime() - started;
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) TimeUnit.NANOSECONDS.timedJoin(worker, remaining);
            assertFalse("worker remains alive after the shared 3500ms close budget", worker.isAlive());
            int resets = 0;
            for (Socket peer : ownedPeers) {
                assertFalse("peer must not assist shutdown", peer.isClosed());
                peer.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                if (assertPeerClosed(peer)) resets++;
            }
            long elapsed = System.nanoTime() - started;
            assertTrue("close + quiet + EOF exceeded 3500ms: " + elapsed, elapsed <= BUDGET_NS);
            assertEquals(-1, server.getBoundPort());
            assertEquals(0, server.buffers.size());
            assertTrue(server.connections.isEmpty());
            assertTrue(server.ctChannel == null || !server.ctChannel.isOpen());
            assertEquals(expectedSuccess, successes.get());
            assertEquals(expectedAborts, aborts.get());
            assertNull(failure.get());
            Logger.getLogger(getClass().getName()).info("close_ms=" + apiNs / 1_000_000.0
                    + "; close_quiet_peer_closed_ms=" + elapsed / 1_000_000.0 + "; peer_resets=" + resets);
        }

        @Override public void close() throws Exception {
            // Rescue only after the assertions; never contributes to a passing observation.
            for (Socket peer : peers) peer.close();
            server.close();
            worker.join(6000);
            assertFalse("fixture left a non-daemon worker", worker.isAlive());
        }
    }

    private static final class TestServer extends AbstractHFXServer {
        TestServer() { super(new NioTransportProvider()); }
        @Override protected ByteBuffer createBuffer(int size) { return ByteBuffer.allocate(size); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> b, int count) {
            throw new UnsupportedOperationException();
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> b, List<RemoteFile> f,
                Directory local, Directory remote, int count) {
            throw new UnsupportedOperationException();
        }
    }
}
