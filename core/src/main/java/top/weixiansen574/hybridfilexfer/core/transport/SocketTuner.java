package top.weixiansen574.hybridfilexfer.core.transport;

import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

import top.weixiansen574.hybridfilexfer.core.transport.nio.NioSocketTuner;

/** Compatibility facade; socket tuning implementation belongs to the isolated NIO package. */
public final class SocketTuner {
    public static final int DEFAULT_SOCKET_BUFFER_SIZE = NioSocketTuner.DEFAULT_SOCKET_BUFFER_SIZE;

    private SocketTuner() {
    }

    public static void tune(SocketChannel channel) {
        NioSocketTuner.tune(channel);
    }

    public static void tune(SocketChannel channel, int bufferSizeBytes) {
        NioSocketTuner.tune(channel, bufferSizeBytes);
    }

    public static void tuneServerSocket(ServerSocketChannel serverChannel) {
        NioSocketTuner.tuneServerSocket(serverChannel);
    }

    public static void tuneServerSocket(ServerSocketChannel serverChannel, int receiveBufferBytes) {
        NioSocketTuner.tuneServerSocket(serverChannel, receiveBufferBytes);
    }
}
