package top.weixiansen574.hybridfilexfer.core.stage0;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Assert;
import org.junit.Test;
import top.weixiansen574.hybridfilexfer.core.AbstractHFXServer;
import top.weixiansen574.hybridfilexfer.core.HFXClient;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ConnectServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.core.protocol.RailType;
import top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider;

/** Ordinary successful protocol setup, then lifecycle-only waiting/closing observations. */
public class Stage0HandshakeLifecycleTest {
    @Test(timeout = 20000) public void validConnectionWaitingForBudgetReplyClosesAndQuiesces() throws Exception { scenario(false, false); }
    @Test(timeout = 20000) public void validControlWaitingForDataHelloClosesAndQuiesces() throws Exception { scenario(true, false); }
    @Test(timeout = 20000) public void normalSuccessfulConnectionClosesAndQuiesces() throws Exception { scenario(false, true); }
    static void scenario(boolean dataHello, boolean normal) throws Exception {
        ThreadGroup group = new ThreadGroup("sampling-handshake");
        CountDownLatch listening = new CountDownLatch(1), reached = new CountDownLatch(1), release = new CountDownLatch(1);
        BareServer server = new BareServer();
        FutureTask<Void> serving = new FutureTask<>(() -> {
            server.startServer(0, Collections.singletonList(new ServerNetInterface("loopback", InetAddress.getLoopbackAddress(), null,
                    RailType.ADB, 1)), normal ? 2 : 0, 1, (ServerHandshakeCallback) java.lang.reflect.Proxy.newProxyInstance(
                            ServerHandshakeCallback.class.getClassLoader(), new Class<?>[] {ServerHandshakeCallback.class},
                            (proxy, method, args) -> {
                                if ("onServerStarted".equals(method.getName())) listening.countDown();
                                if ("onConnectSuccess".equals(method.getName())) server.successes.incrementAndGet();
                                if ("onHandshakeAborted".equals(method.getName())) server.aborts.incrementAndGet();
                                return null;
                            }));
            return null;
        });
        Thread worker = start(group, serving, "valid-handshake-server");
        Client client = null; SocketChannel silent = null; FutureTask<Boolean> connecting = null;
        Thread clientWorker = null;
        try {
            Assert.assertTrue(listening.await(2500, TimeUnit.MILLISECONDS));
            client = new Client(server.getBoundPort(), reached, release, dataHello, normal);
            Client active = client;
            ConnectServerCallback callback = (ConnectServerCallback) java.lang.reflect.Proxy.newProxyInstance(
                    ConnectServerCallback.class.getClassLoader(), new Class<?>[] {ConnectServerCallback.class},
                    (proxy, method, args) -> {
                        if (dataHello && "onConnectingTransferChannel".equals(method.getName())) {
                            reached.countDown(); Assert.assertTrue(release.await(10, TimeUnit.SECONDS));
                        }
                        return null;
                    });
            connecting = new FutureTask<>(() -> active.connect(callback));
            clientWorker = start(group, connecting, "valid-handshake-client");
            if (normal) {
                Assert.assertTrue(connecting.get(3, TimeUnit.SECONDS));
                serving.get(3, TimeUnit.SECONDS);
                Assert.assertTrue(client.isSessionActive());
                Assert.assertTrue(server.isSessionActive());
                Assert.assertEquals(2, server.getAllocatedBufferCount());
                Assert.assertEquals(1, client.getAllocatedBufferCount());
            }
            else {
                Assert.assertTrue("normal negotiation reached gate", reached.await(3, TimeUnit.SECONDS));
                if (dataHello) silent = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getBoundPort()));
                HandshakeTestSupport.awaitRead(worker,
                        dataHello ? "top.weixiansen574.hybridfilexfer.core.transport.DataChannelRegistration"
                                : "top.weixiansen574.nio.DataByteChannel",
                        dataHello ? "readClientHelloWithTimeout" : "readBoolean");
            }
            long start = System.nanoTime();
            long end = start + HandshakeTestSupport.BUDGET;
            server.close();
            long returned = System.nanoTime();
            Assert.assertTrue("API <=3.5s", returned <= end);
            HandshakeTestSupport.join(worker, end);
            Assert.assertFalse(server.isControlSessionAlive());
            Assert.assertFalse(server.isSessionActive());
            Assert.assertEquals(-1, server.getBoundPort());
            Assert.assertEquals(0, server.getAllocatedBufferCount());
            Assert.assertEquals(normal ? 1 : 0, server.successes.get());
            Assert.assertEquals(normal ? 0 : 1, server.aborts.get());
            if (normal) serving.get(100, TimeUnit.MILLISECONDS);
            else {
                java.util.concurrent.ExecutionException failure = Assert.assertThrows(
                        java.util.concurrent.ExecutionException.class, () -> serving.get(100, TimeUnit.MILLISECONDS));
                Assert.assertTrue(failure.getCause() instanceof java.io.IOException);
            }
            // Neither client shutdown nor releasing its gate helps the server reach quiet.
            if (silent != null) HandshakeTestSupport.peerClosed(silent.socket(), end);
            long quiet = System.nanoTime();
            release.countDown();
            client.requestShutdown();
            HandshakeTestSupport.join(clientWorker, end);
            HandshakeTestSupport.joinGroup(group, end);
            if (!normal) Assert.assertFalse("cancelled setup must not publish", connecting.get(100, TimeUnit.MILLISECONDS));
            Assert.assertFalse(client.isControlSessionAlive());
            Assert.assertEquals(0, client.getAllocatedBufferCount());
            Assert.assertTrue("close + all workers <=3.5s", System.nanoTime() <= end);
            System.out.println("case=" + (normal ? "normal" : dataHello ? "data-hello" : "budget")
                    + "; api_ms=" + (returned - start) / 1_000_000.0
                    + "; autonomous_server_quiet_ms=" + (quiet - start) / 1_000_000.0
                    + "; all_workers_ms=" + (System.nanoTime() - start) / 1_000_000.0);

        } finally {
            if (silent != null) silent.close(); if (client != null) client.requestShutdown(); release.countDown(); server.close();
            long cleanupEnd = System.nanoTime() + HandshakeTestSupport.BUDGET;
            HandshakeTestSupport.join(worker, cleanupEnd);
            if (clientWorker != null) HandshakeTestSupport.join(clientWorker, cleanupEnd);
            HandshakeTestSupport.joinGroup(group, cleanupEnd);
        }
    }
    private static Thread start(ThreadGroup group, Runnable action, String name) {
        Thread thread = new Thread(group, action, name);
        thread.start();
        return thread;
    }
    private static final class BareServer extends AbstractHFXServer {
        BareServer() { super(new NioTransportProvider()); }
        final java.util.concurrent.atomic.AtomicInteger successes = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger aborts = new java.util.concurrent.atomic.AtomicInteger();
        @Override protected ByteBuffer createBuffer(int size) { return ByteBuffer.allocate(4); }
        @Override protected WriteFileCall createWriteFileCall(java.util.concurrent.LinkedBlockingDeque<ByteBuffer> pool, int rails) { throw new AssertionError(); }
        @Override protected ReadFileCall createReadFileCall(java.util.concurrent.LinkedBlockingDeque<ByteBuffer> pool, List<RemoteFile> files,
                Directory here, Directory there, int rails) { throw new AssertionError(); }
    }
    private static final class Client extends HFXClient {
        final CountDownLatch reached, release;
        final boolean dataHello, normal;
        Client(int port, CountDownLatch reached, CountDownLatch release, boolean dataHello, boolean normal) {
            super("127.0.0.1", port, "sampling-home", new NioTransportProvider()); this.reached = reached; this.release = release;
            this.dataHello = dataHello; this.normal = normal; setClientCapabilities(0); setRequestedAdbStreams(1);
        }
        @Override public ByteBuffer createBuffer(int size) {
            if (!normal && !dataHello) {
                reached.countDown();
                try { Assert.assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return null; }
            }
            return ByteBuffer.allocate(4);
        }
        @Override public long getAvailableMemoryMB() { return 64; }
        @Override protected boolean deleteLocalFile(String path) { throw new AssertionError(); }
        @Override protected boolean mkdir(String parent, String child) { throw new AssertionError(); }
        @Override protected List<RemoteFile> listFiles(String path) { throw new AssertionError(); }
        @Override protected WriteFileCall createWriteFileCall(java.util.concurrent.LinkedBlockingDeque<ByteBuffer> pool, int rails) { throw new AssertionError(); }
        @Override protected ReadFileCall createReadFileCall(java.util.concurrent.LinkedBlockingDeque<ByteBuffer> pool, List<RemoteFile> files,
                Directory here, Directory there, int rails) { throw new AssertionError(); }
    }
}
