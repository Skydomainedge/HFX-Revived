package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.IOException;
import java.nio.ByteBuffer;

import top.weixiansen574.hybridfilexfer.core.protocol.DataChannelHandshake;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.nio.DataByteChannel;

/** Executes existing HFXD registration using an already owned transport. Never closes it. */
public final class DataChannelRegistration {
    private DataChannelRegistration() {
    }

    public static void writeClientHelloAndAwaitAck(TransportChannel channel, byte[] sessionToken,
                                                  int railId, int streamIndex, int timeoutMs) throws IOException {
        new DataByteChannel(channel).writeFully(
                DataChannelHandshake.encodeClientHello(sessionToken, railId, streamIndex));
        ByteBuffer ack = ByteBuffer.allocate(1);
        channel.readFullyWithTimeout(ack, timeoutMs);
        if (ack.get(0) != DataChannelHandshake.ACK_OK) {
            throw new IOException("Server rejected HFXD data channel (railId=" + railId
                    + ", streamIdx=" + streamIndex + ")");
        }
    }

    public static DataChannelHandshake.DataHello readClientHelloWithTimeout(TransportChannel channel, int timeoutMs)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(ProtocolConstants.DATA_HELLO_LENGTH);
        channel.readFullyWithTimeout(buffer, timeoutMs);
        buffer.flip();
        return DataChannelHandshake.decodeClientHello(buffer);
    }

    public static void writeServerAck(TransportChannel channel, boolean accepted) throws IOException {
        new DataByteChannel(channel).writeByte(accepted ? DataChannelHandshake.ACK_OK : DataChannelHandshake.ACK_REJECT);
    }
}
