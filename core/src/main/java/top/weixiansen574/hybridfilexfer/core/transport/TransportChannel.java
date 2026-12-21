package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.GatheringByteChannel;

import top.weixiansen574.nio.DataByteChannel;

/** A single owned duplex connection. Closing it must release blocked I/O. */
public interface TransportChannel extends ByteChannel, GatheringByteChannel {
    default DataByteChannel dataChannel() {
        return new DataByteChannel(this);
    }

    void bind(InetAddress address) throws IOException;

    void connect(InetAddress address, int port, int timeoutMs) throws IOException;

    void readFullyWithTimeout(ByteBuffer destination, int timeoutMs) throws IOException;

    /** A wait owns readiness resources, never the connection. Await restores blocking mode. */
    ReadWait openReadWait() throws IOException;

    void awaitPeerClose(int timeoutMs) throws IOException;

    void closeAbortively();

    interface ReadWait extends Closeable {
        boolean await(long timeoutMs) throws IOException;

        /** Nonblocking probe; used only when this wait has exclusive read ownership. */
        int read(ByteBuffer destination) throws IOException;

        void wakeup();
    }
}
