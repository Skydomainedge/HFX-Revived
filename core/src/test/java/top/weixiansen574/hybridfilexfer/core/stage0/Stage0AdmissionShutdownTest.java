package top.weixiansen574.hybridfilexfer.core.stage0;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import top.weixiansen574.hybridfilexfer.core.AbstractHFXServer;
import top.weixiansen574.hybridfilexfer.core.HFXService;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ClientCallBack;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator;
import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator.ShutdownReport;
import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator.Task;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.nio.DataByteChannel;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class Stage0AdmissionShutdownTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void p006UnboundListenerHasNoBoundPort() throws Exception {
        BareServer server = new BareServer();
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            server.listener(listener);
            assertEquals(-1, server.getBoundPort());
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            assertEquals(((InetSocketAddress) listener.getLocalAddress()).getPort(), server.getBoundPort());
        } finally { server.close(); }
        assertEquals(-1, server.getBoundPort());
    }

    @Test public void p006NormalHandshakePublishesAndCloses() throws Exception {
        Stage0HandshakeLifecycleTest.scenario(false, true);
    }

    @Test public void p006CloseWhileMagicIsPartial() throws Exception { stalledField(0); }
    @Test public void p006CloseWhileVersionIsPartial() throws Exception { stalledField(1); }
    @Test public void p006CloseWhileCapabilitiesArePartial() throws Exception { stalledField(2); }
    @Test public void p006CloseWhileClientIdLengthIsPartial() throws Exception { stalledField(3); }
    @Test public void p006CloseWhileClientIdBodyIsPartial() throws Exception { stalledField(4); }
    @Test public void p006CloseWhileNonceIsPartial() throws Exception { stalledField(5); }
    @Test public void p006CloseWhileStreamRequestIsMissing() throws Exception { stalledField(6); }
    @Test public void p006CloseWhileExpectedStreamCountIsPartial() throws Exception { stalledField(7); }
    @Test public void p006CloseWhileDegradedCountIsPartial() throws Exception { stalledField(8); }
    @Test public void p006CloseWhileDegradedRailIdIsPartial() throws Exception { stalledField(9); }
    @Test public void p006CloseWhileDegradedRailNameIsPartial() throws Exception { stalledField(10); }
    @Test public void p006CloseWhileDegradedReasonIsPartial() throws Exception { stalledField(11); }
    @Test public void p006CloseWhileDegradedDetailIsPartial() throws Exception { stalledField(12); }
    @Test public void p006CloseWhileRemoteBufferAcknowledgmentIsMissing() throws Exception { stalledField(13); }
    @Test public void p006CloseWhileRemoteFilesystemIsPartial() throws Exception { stalledField(14); }
    @Test public void p006CloseWhileRemoteHomeLengthIsPartial() throws Exception { stalledField(15); }
    @Test public void p006CloseWhileRemoteHomeBodyIsPartial() throws Exception { stalledField(16); }

    private static void stalledField(int field) throws Exception {
        BareServer server = new BareServer();
        CountDownLatch listening = new CountDownLatch(1);
        AtomicInteger aborted = new AtomicInteger();
        FutureTask<Void> accept = new FutureTask<>(() -> {
            server.startServer(0, Collections.singletonList(new ServerNetInterface("loopback",
                    InetAddress.getByName("127.0.0.1"), null)), 16, 16,
                    (ServerHandshakeCallback) Proxy.newProxyInstance(ServerHandshakeCallback.class.getClassLoader(),
                            new Class<?>[]{ServerHandshakeCallback.class}, (proxy, method, args) -> {
                                if ("onServerStarted".equals(method.getName())) listening.countDown();
                                if ("onHandshakeAborted".equals(method.getName())) aborted.incrementAndGet();
                                return null;
                            }));
            return null;
        });
        Thread worker = start(accept, "stage0-initial-handshake");
        SocketChannel peer = null;
        try {
            assertTrue(listening.await(2500, TimeUnit.MILLISECONDS));
            peer = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getBoundPort()));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            if (field >= 7) postRailPrefix(out, field);
            else if (field == 0) out.write(Arrays.copyOf(ProtocolConstants.MAGIC_CONTROL_BYTES, 3));
            else {
                out.write(ProtocolConstants.MAGIC_CONTROL_BYTES);
                if (field == 1) out.write(new byte[]{0, 0, 0});
                else {
                    out.writeInt(HFXService.VERSION_CODE);
                    if (field == 2) out.write(new byte[]{0, 0, 0});
                    else {
                        out.writeInt(0);
                        if (field == 3) out.writeByte(0);
                        else if (field == 4) { out.writeShort(4); out.writeByte('x'); }
                        else {
                            out.writeUTF("stage0");
                            out.write(new byte[field == 5 ? ProtocolConstants.NONCE_LENGTH - 1 : ProtocolConstants.NONCE_LENGTH]);
                        }
                    }
                }
            }
            ByteBuffer prefix = ByteBuffer.wrap(bytes.toByteArray());
            while (prefix.hasRemaining()) peer.write(prefix);
            long waitingDeadline = deadline();
            boolean reached;
            do {
                HandshakeTestSupport.Input input = server.input;
                reached = input != null && input.consumed == bytes.size()
                        && HandshakeTestSupport.nativeRead(worker)
                        && HandshakeTestSupport.hasFrame(worker, DataByteChannel.class.getName(), "readFully");
                if (!reached) Thread.sleep(2);
            } while (!reached && worker.isAlive() && System.nanoTime() < waitingDeadline);
            assertTrue("full prefix must be consumed at partial field " + field, reached);
            long closing = System.nanoTime();
            long end = closing + HandshakeTestSupport.BUDGET;
            server.close();
            assertTrue("close return remains bounded", System.nanoTime() < end);
            HandshakeTestSupport.join(worker, end);
            assertTrue(accept.isDone());
            java.util.concurrent.ExecutionException failure = assertThrows(
                    java.util.concurrent.ExecutionException.class, () -> accept.get(100, TimeUnit.MILLISECONDS));
            assertTrue("shutdown reports I/O cancellation", failure.getCause() instanceof IOException);
            assertFalse(server.isControlSessionAlive());
            assertFalse(server.isSessionActive());
            assertEquals(-1, server.getBoundPort());
            assertEquals(0, server.getAllocatedBufferCount());
            assertEquals(1, aborted.get());
            HandshakeTestSupport.peerClosed(peer.socket(), end);
            System.out.println("partial_field=" + field + "; consumed=" + bytes.size()
                    + "; close_quiet_peer_ms=" + (System.nanoTime() - closing) / 1_000_000.0);

        } finally {
            if (peer != null) peer.close();
            server.close(); join(worker, deadline());
        }
    }

    private static void postRailPrefix(DataOutputStream out, int field) throws IOException {
        out.write(ProtocolConstants.MAGIC_CONTROL_BYTES); out.writeInt(HFXService.VERSION_CODE);
        out.writeInt(ProtocolConstants.CAP_DECOUPLED_DATA_RAILS); out.writeUTF("stage0");
        out.write(new byte[ProtocolConstants.NONCE_LENGTH]); out.writeByte(1);
        // A control-only degraded rail uses the ordinary decoupled commit path, with no native buffers.
        out.writeBoolean(true);
        if (field == 7) { out.write(new byte[3]); return; }
        out.writeInt(0);
        if (field == 8) { out.write(new byte[3]); return; }
        out.writeInt(1);
        if (field == 9) { out.write(new byte[3]); return; }
        out.writeInt(0);
        if (field == 10) { out.writeShort(4); out.writeByte('x'); return; }
        out.writeUTF("loopback");
        if (field == 11) { out.writeShort(4); out.writeByte('x'); return; }
        out.writeUTF("SYNTHETIC");
        if (field == 12) { out.writeShort(4); out.writeByte('x'); return; }
        out.writeUTF("synthetic degraded rail");
        if (field == 13) return;
        out.writeBoolean(true);
        if (field == 14) { out.write(new byte[3]); return; }
        out.writeInt(Directory.FILE_SYSTEM_UNIX);
        if (field == 15) out.writeByte(0);
        else { out.writeShort(4); out.writeByte('/'); }
    }

    @Test public void p006ShutdownReportSeparatesTimeoutFailureAndInterruptibleExit() throws Exception { shutdownReport(false); }
    @Test public void p006ShutdownReturnDoesNotMeanIgnoringWorkerIsSilent() throws Exception { shutdownReport(true); }

    private static void shutdownReport(boolean ignoreInterrupt) throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), exited = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        try {
            long start = System.nanoTime();
            ShutdownReport report = new BoundedShutdownCoordinator().shutdown(Collections.<Task>emptyList(), Arrays.asList(
                    new Task("synthetic-blocked-disk", () -> {
                        worker.set(Thread.currentThread()); entered.countDown();
                        try {
                            while (true) {
                                try { release.await(); break; }
                                catch (InterruptedException e) { if (!ignoreInterrupt) return; }
                            }
                        } finally { exited.countDown(); }
                    }), new Task("synthetic-failed-close", () -> { throw new IllegalStateException("injected close"); })));
            assertTrue(entered.await(100, TimeUnit.MILLISECONDS));
            assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(3500));
            assertTrue(report.elapsedMs < 3500);
            assertEquals(Collections.singletonList("synthetic-blocked-disk"), report.timedOutTasks);
            assertEquals(Collections.singletonList("synthetic-failed-close"), report.failedTasks);
            assertTrue(worker.get().isDaemon());
            if (ignoreInterrupt) {
                assertEquals("timed-out worker remains in use until external release", 1, exited.getCount());
                assertTrue(worker.get().isAlive());
            } else assertTrue(exited.await(500, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            assertTrue(exited.await(2500, TimeUnit.MILLISECONDS));
            join(worker.get(), deadline());
        }
    }

    @Test public void p003ExpectedStreamsRejectsNegativeAndDegradedCountOverflow() throws Exception {
        assertNotNull(commit(0, 0));
        assertNull(commit(-1, 0));
        assertNull(commit(0, -1));
        assertNull(commit(0, 65));
    }

    @Test public void p003ExpectedStreamsAboveAdmittedRailsStillCommitsEmptyConnectionSet() throws Exception {
        assertNotNull("baseline: 100001 requested streams with zero admitted rails is accepted", commit(100001, 0));
    }

    private static Object commit(int expectedStreams, int degradedCount) throws Exception {
        BareServer server = new BareServer();
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            try (SocketChannel peer = SocketChannel.open(listener.getLocalAddress()); SocketChannel control = listener.accept()) {
                DataByteChannel output = new DataByteChannel(peer);
                output.writeBoolean(true); output.writeInt(expectedStreams); output.writeInt(degradedCount);
                Method accept = AbstractHFXServer.class.getDeclaredMethod("acceptDataChannelsDecoupled",
                        ServerSocketChannel.class, SocketChannel.class, DataByteChannel.class, List.class,
                        int[].class, int.class, byte[].class, ServerHandshakeCallback.class);
                accept.setAccessible(true);
                Object outcome = accept.invoke(server, listener, control, new DataByteChannel(control),
                        Collections.emptyList(), new int[0], 0, new byte[ProtocolConstants.SESSION_TOKEN_LENGTH], null);
                if (outcome != null) {
                    java.lang.reflect.Field connections = outcome.getClass().getDeclaredField("connections");
                    connections.setAccessible(true); assertTrue(((List<?>) connections.get(outcome)).isEmpty());
                }
                return outcome;
            }
        } finally { server.close(); }
    }

    @Test public void p003OversizedFileListIsAdmittedBeforeAnyEntryExists() throws Exception {
        BareServer server = new BareServer();
        AtomicInteger entryReads = new AtomicInteger();
        IOException sentinel = new IOException("synthetic first entry");
        Method handler = AbstractHFXServer.class.getDeclaredMethod("handlePeerSendFiles", ClientCallBack.class);
        handler.setAccessible(true);
        try (ByteChannel inert = new ByteChannel() {
            public int read(ByteBuffer dst) { throw new AssertionError(); }
            public int write(ByteBuffer src) { throw new AssertionError(); }
            public boolean isOpen() { return true; }
            public void close() { }
        }) {
            server.setControl(new DataByteChannel(inert) {
                @Override public int readInt() { return 100001; }
                @Override public String readUTF() throws IOException { entryReads.incrementAndGet(); throw sentinel; }
            });
            InvocationTargetException error = assertThrows(InvocationTargetException.class, () -> handler.invoke(server, new Object[]{null}));
            assertSame(sentinel, error.getCause());
            assertEquals("baseline: list allocation/admission precedes first path read", 1, entryReads.get());
            assertEquals(0, server.getAllocatedBufferCount());
        } finally { server.close(); }
    }

    @Test public void p003LazyBufferCountHasNoUpperAdmissionGuard() throws Exception {
        BareServer server = new BareServer();
        try {
            server.plan(2); server.allocate(); assertEquals(2, server.allocations.get());
            server.reset(); server.plan(Integer.MAX_VALUE); server.failAllocation = true;
            assertThrows(IOException.class, server::allocate);
            assertEquals("baseline: extreme count reaches allocator instead of admission rejection", 1, server.allocations.get());
            assertEquals(0, server.getAllocatedBufferCount());
        } finally { server.close(); }
    }

    private static final class BareServer extends AbstractHFXServer {
        BareServer() { super(new top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider()); }
        volatile HandshakeTestSupport.Input input;
        @Override protected DataByteChannel createHandshakeChannel(SocketChannel socket) {
            input = new HandshakeTestSupport.Input(socket);
            return new DataByteChannel(input);
        }
        final AtomicInteger allocations = new AtomicInteger();
        boolean failAllocation;
        void plan(int count) { plannedLocalBufferCount = count; connections = Collections.singletonList(null); }
        void allocate() throws IOException { ensureTransferBuffersAllocated(); }
        void reset() { buffers.clear(); allocations.set(0); }
        void setControl(DataByteChannel control) { ctChannel = control; }
        void listener(ServerSocketChannel listener) { serverSocketChannel = listener; }
        @Override protected ByteBuffer createBuffer(int size) { throw new AssertionError("no eager allocation"); }
        @Override protected ByteBuffer allocateLazyBuffer(int size) { allocations.incrementAndGet(); return failAllocation ? null : ByteBuffer.allocate(4); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> pool, int rails) { throw new AssertionError(); }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> pool,
                List<RemoteFile> files, Directory local, Directory remote, int rails) { throw new AssertionError(); }
    }
    private static Thread start(Runnable action, String name) { Thread t = new Thread(action, name); t.setDaemon(true); t.start(); return t; }
    private static long deadline() { return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(3500); }
    private static void join(Thread worker, long deadline) throws InterruptedException {
        if (worker == null) return;
        long remaining = deadline - System.nanoTime(); assertTrue(remaining > 0);
        worker.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))); assertFalse(worker.isAlive());
    }
}
