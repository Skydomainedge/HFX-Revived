package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.weixiansen574.hybridfilexfer.core.transport.ServerAdmissionReadiness;
import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportListener;

/** Owns accepted channels until core protocol handling publishes or rejects a handshake. */
final class ServerAdmissionScheduler {
    private final TransportListener listener;
    private final Object lock = new Object();
    private final Set<TransportChannel> pending = new HashSet<>();
    private boolean cancelled;

    ServerAdmissionScheduler(TransportListener listener) {
        this.listener = listener;
    }

    TransportChannel acceptControl() throws IOException {
        return acceptAndOwn();
    }

    TransportChannel acceptData() throws IOException {
        return acceptAndOwn();
    }

    ServerAdmissionReadiness.Event awaitDataAdmission(TransportChannel controlSocket, long timeoutMs)
            throws IOException {
        requireActive();
        ServerAdmissionReadiness.Event event = listener.awaitAdmission(controlSocket, timeoutMs);
        requireActive();
        return event;
    }

    void forget(TransportChannel socket) {
        synchronized (lock) {
            pending.remove(socket);
        }
    }

    /** Transfers all provisional socket ownership to the published core session. */
    void publishAccepted() throws IOException {
        synchronized (lock) {
            requireActive();
            pending.clear();
        }
    }

    void closePending() {
        closeSnapshot(false);
    }

    void cancel() {
        closeSnapshot(true);
        try {
            listener.close();
        } catch (IOException ignored) {
        }
    }

    private TransportChannel acceptAndOwn() throws IOException {
        requireActive();
        TransportChannel socket = listener.accept();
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
        List<TransportChannel> sockets;
        synchronized (lock) {
            if (cancel) {
                cancelled = true;
            }
            sockets = new ArrayList<>(pending);
            pending.clear();
        }
        for (TransportChannel socket : sockets) {
            closeQuietly(socket);
        }
    }

    private void requireActive() throws IOException {
        synchronized (lock) {
            if (cancelled || !listener.isOpen()) {
                throw new IOException("Server admission was cancelled");
            }
        }
    }

    private static void closeQuietly(TransportChannel socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
