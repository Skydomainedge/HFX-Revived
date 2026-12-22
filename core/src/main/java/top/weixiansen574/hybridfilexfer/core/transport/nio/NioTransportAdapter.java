package top.weixiansen574.hybridfilexfer.core.transport.nio;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

import top.weixiansen574.hybridfilexfer.core.transport.ServerAdmissionReadiness;
import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportListener;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;
import top.weixiansen574.nio.DataByteChannel;

/** Internal shared JDK/Android implementation behind the legacy provider facade. */
public final class NioTransportAdapter implements TransportProvider, ServerAdmissionReadiness {
    @Override
    public TransportChannel open() throws IOException {
        SocketChannel socket = SocketChannel.open();
        NioSocketTuner.tune(socket);
        return new Connection(socket);
    }

    @Override
    public TransportListener openListener() throws IOException {
        ServerSocketChannel server = ServerSocketChannel.open();
        try {
            NioSocketTuner.tuneServerSocket(server);
            return new Listener(server);
        } catch (RuntimeException | Error failure) {
            server.close();
            throw failure;
        }
    }

    @Override
    public TransportListener adaptListener(NetworkChannel listener) throws IOException {
        if (listener instanceof ServerSocketChannel server) {
            return new Listener(server);
        }
        throw new IOException("NIO listener adoption requires a server socket channel");
    }

    private static final class Listener implements TransportListener {
        private final ServerSocketChannel server;
        private final NioServerAdmissionScheduler readiness = new NioServerAdmissionScheduler();

        Listener(ServerSocketChannel server) {
            this.server = server;
        }

        @Override
        public void bind(int port) throws IOException {
            server.bind(new InetSocketAddress(port));
        }

        @Override
        public int localPort() throws IOException {
            return server.getLocalAddress() instanceof InetSocketAddress address ? address.getPort() : -1;
        }

        @Override
        public boolean isOpen() {
            return server.isOpen();
        }

        @Override
        public TransportChannel accept() throws IOException {
            SocketChannel socket = server.accept();
            if (socket == null) {
                return null;
            }
            try {
                socket.configureBlocking(true);
                NioSocketTuner.tune(socket);
                return new Connection(socket);
            } catch (IOException | RuntimeException | Error failure) {
                socket.close();
                throw failure;
            }
        }

        @Override
        public ServerAdmissionReadiness.Event awaitAdmission(TransportChannel control, long timeoutMs)
                throws IOException {
            if (!(control instanceof Connection connection)) {
                throw new IOException("NIO admission requires a control connection from this adapter");
            }
            return readiness.awaitOwned(server, connection.socket, timeoutMs);
        }

        @Override
        public void close() throws IOException {
            readiness.cancel();
            server.close();
        }
    }

    /** Only this adapter can unwrap its connection for the historical protected handshake hook. */
    public static DataByteChannel legacyHandshakeChannel(TransportChannel channel,
            NioServerCompatibility.HandshakeFactory factory) {
        if (channel instanceof Connection connection) {
            return factory.wrap(connection.socket);
        }
        return channel.dataChannel();
    }

    @Override
    public TransportChannel adapt(ByteChannel channel) {
        if (channel instanceof TransportChannel) {
            return (TransportChannel) channel;
        }
        if (!(channel instanceof SocketChannel)) {
            return null;
        }
        NioSocketTuner.tune((SocketChannel) channel);
        return new Connection((SocketChannel) channel);
    }

    @Override
    public void configureListener(NetworkChannel listener) {
        if (listener instanceof ServerSocketChannel) {
            NioSocketTuner.tuneServerSocket((ServerSocketChannel) listener);
        }
    }

    @Override
    public Event awaitServerAdmission(NetworkChannel listener,
                                      ByteChannel controlSocket,
                                      long timeoutMs) throws IOException {
        return NioServerAdmissionScheduler.await(listener, controlSocket, timeoutMs);
    }

    private static final class Connection implements TransportChannel {
        private final SocketChannel socket;

        Connection(SocketChannel socket) {
            this.socket = socket;
        }

        @Override
        public DataByteChannel dataChannel() {
            return new DataByteChannel(this) {
                @Override
                public ByteChannel getOrigin() {
                    return socket;
                }
            };
        }

        @Override
        public void bind(InetAddress address) throws IOException {
            socket.bind(new InetSocketAddress(address, 0));
        }

        @Override
        public void connect(InetAddress address, int port, int timeoutMs) throws IOException {
            socket.socket().connect(new InetSocketAddress(address, port), timeoutMs);
        }

        @Override
        public int read(ByteBuffer destination) throws IOException {
            return socket.read(destination);
        }

        @Override
        public int write(ByteBuffer source) throws IOException {
            return socket.write(source);
        }

        @Override
        public long write(ByteBuffer[] sources, int offset, int length) throws IOException {
            return socket.write(sources, offset, length);
        }

        @Override
        public long write(ByteBuffer[] sources) throws IOException {
            return socket.write(sources);
        }

        @Override
        public boolean isOpen() {
            return socket.isOpen();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }

        @Override
        public void closeAbortively() {
            try {
                socket.socket().setSoLinger(true, 0);
            } catch (Exception ignored) {
            }
            try {
                close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void awaitPeerClose(int timeoutMs) throws IOException {
            socket.socket().setSoTimeout(timeoutMs);
            socket.socket().getInputStream().read();
        }

        @Override
        public void readFullyWithTimeout(ByteBuffer destination, int timeoutMs) throws IOException {
            boolean wasBlocking = socket.isBlocking();
            if (wasBlocking) {
                socket.configureBlocking(false);
            }
            try (Selector selector = Selector.open()) {
                socket.register(selector, SelectionKey.OP_READ);
                long deadline = System.nanoTime() + Math.max(100L, timeoutMs) * 1_000_000L;
                while (destination.hasRemaining()) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedIOException("Interrupted waiting for handshake bytes");
                    }
                    int count = socket.read(destination);
                    if (count < 0) {
                        throw new EOFException("EOF while reading HFXD handshake");
                    }
                    if (!destination.hasRemaining()) {
                        break;
                    }
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        throw new SocketTimeoutException("Timed out waiting for HFXD handshake bytes");
                    }
                    selector.select(Math.max(1L, Math.min(250L, remaining / 1_000_000L)));
                    selector.selectedKeys().clear();
                }
            } finally {
                if (wasBlocking && socket.isOpen()) {
                    socket.configureBlocking(true);
                }
            }
        }

        @Override
        public ReadWait openReadWait() throws IOException {
            return new NioReadWait(socket);
        }
    }

    private static final class NioReadWait implements TransportChannel.ReadWait {
        private final SocketChannel socket;
        private final Selector selector;

        NioReadWait(SocketChannel socket) throws IOException {
            this.socket = socket;
            this.selector = Selector.open();
        }

        @Override
        public boolean await(long timeoutMs) throws IOException {
            SelectionKey key = null;
            try {
                socket.configureBlocking(false);
                key = socket.register(selector, SelectionKey.OP_READ);
                selector.select(Math.max(1L, timeoutMs));
                return key.isValid() && key.isReadable();
            } finally {
                restore(key);
            }
        }

        @Override
        public int read(ByteBuffer destination) throws IOException {
            try {
                socket.configureBlocking(false);
                return socket.read(destination);
            } finally {
                restore(null);
            }
        }

        private void restore(SelectionKey key) throws IOException {
            if (key != null) {
                key.cancel();
            }
            selector.selectNow();
            if (socket.isOpen()) {
                socket.configureBlocking(true);
            }
        }

        @Override
        public void wakeup() {
            selector.wakeup();
        }

        @Override
        public void close() throws IOException {
            selector.close();
        }
    }
}
