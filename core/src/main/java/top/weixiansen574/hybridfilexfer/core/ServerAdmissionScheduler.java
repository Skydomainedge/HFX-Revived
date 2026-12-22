package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.weixiansen574.hybridfilexfer.core.transport.ServerAdmissionReadiness;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;

/** Owns accepted channels until core protocol handling publishes or rejects a handshake. */
final class ServerAdmissionScheduler {
    private final ServerSocketChannel listener;
    private final ServerAdmissionReadiness readiness;
    private final Object lock = new Object();
    private final Set<SocketChannel> pending = new HashSet<>();
    private boolean cancelled;

    ServerAdmissionScheduler(ServerSocketChannel listener, TransportProvider provider) {
        this.listener = listener;
        this.readiness = provider instanceof ServerAdmissionReadiness
                ? (ServerAdmissionReadiness) provider : null;
    }

    SocketChannel acceptControl() throws IOException {
        return acceptAndOwn();
    }

    SocketChannel acceptData() throws IOException {
        return acceptAndOwn();
    }

    ServerAdmissionReadiness.Event awaitDataAdmission(ByteChannel controlSocket, long timeoutMs)
            throws IOException {
        if (readiness == null) {
            throw new IOException("Transport provider does not support server admission readiness");
        }
        return readiness.awaitServerAdmission(listener, controlSocket, timeoutMs);
    }

    void forget(SocketChannel socket) {
        synchronized (lock) {
            pending.remove(socket);
        }
    }

    /** Transfers all provisional socket ownership to the published core session. */
    void publishAccepted() {
        synchronized (lock) {
            pending.clear();
        }
    }

    void closePending() {
        closeSnapshot(false);
    }

    void cancel() {
        closeSnapshot(true);
    }

    private SocketChannel acceptAndOwn() throws IOException {
        SocketChannel socket = listener.accept();
        if (socket == null) {
            return null;
        }
        synchronized (lock) {
            if (cancelled || !listener.isOpen()) {
                closeQuietly(socket);
                throw new IOException("Server admission was cancelled");
            }
            pending.add(socket);
        }
        return socket;
    }

    private void closeSnapshot(boolean cancel) {
        List<SocketChannel> sockets;
        synchronized (lock) {
            if (cancel) {
                cancelled = true;
            }
            sockets = new ArrayList<>(pending);
            pending.clear();
        }
        for (SocketChannel socket : sockets) {
            closeQuietly(socket);
        }
    }

    private static void closeQuietly(SocketChannel socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
