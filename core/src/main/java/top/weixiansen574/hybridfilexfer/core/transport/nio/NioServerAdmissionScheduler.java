package top.weixiansen574.hybridfilexfer.core.transport.nio;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

import top.weixiansen574.hybridfilexfer.core.transport.ServerAdmissionReadiness;

/** Owns the readiness wait used while a server admits data rails for a control session. */
final class NioServerAdmissionScheduler {
    private NioServerAdmissionScheduler() {
    }

    static ServerAdmissionReadiness.Event await(NetworkChannel listener,
                                                ByteChannel controlSocket,
                                                long timeoutMs) throws IOException {
        if (!(listener instanceof ServerSocketChannel) || !(controlSocket instanceof SocketChannel)) {
            throw new IOException("Server admission requires NIO server and socket channels");
        }
        ServerSocketChannel server = (ServerSocketChannel) listener;
        SocketChannel control = (SocketChannel) controlSocket;
        try (Selector selector = Selector.open()) {
            server.configureBlocking(false);
            control.configureBlocking(false);
            server.register(selector, SelectionKey.OP_ACCEPT);
            control.register(selector, SelectionKey.OP_READ);
            selector.select(Math.max(1L, timeoutMs));

            SelectionKey controlKey = control.keyFor(selector);
            if (controlKey != null && controlKey.isValid() && controlKey.isReadable()) {
                return ServerAdmissionReadiness.Event.CONTROL_READY;
            }
            SelectionKey listenerKey = server.keyFor(selector);
            if (listenerKey != null && listenerKey.isValid() && listenerKey.isAcceptable()) {
                return ServerAdmissionReadiness.Event.LISTENER_READY;
            }
            return ServerAdmissionReadiness.Event.TIMED_OUT;
        } finally {
            restoreBlocking(server);
            restoreBlocking(control);
        }
    }

    private static void restoreBlocking(java.nio.channels.SelectableChannel channel) {
        if (channel.isOpen()) {
            try {
                channel.configureBlocking(true);
            } catch (IOException ignored) {
                // Preserve the admission failure; the owning server closes the channel on teardown.
            }
        }
    }
}
