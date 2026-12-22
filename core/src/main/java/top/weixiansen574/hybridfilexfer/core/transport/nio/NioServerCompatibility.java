package top.weixiansen574.hybridfilexfer.core.transport.nio;

import java.nio.channels.SocketChannel;

import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.nio.DataByteChannel;

/** Explicit legacy hook bridge. Never creates, binds, adopts or selects a transport. */
public final class NioServerCompatibility {
    private NioServerCompatibility() {
    }

    @FunctionalInterface
    public interface HandshakeFactory {
        DataByteChannel wrap(SocketChannel channel);
    }

    public static DataByteChannel handshakeChannel(TransportChannel channel, HandshakeFactory factory) {
        return NioTransportAdapter.legacyHandshakeChannel(channel, factory);
    }
}
