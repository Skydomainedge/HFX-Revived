package top.weixiansen574.hybridfilexfer.core.protocol;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Explicit data channel registration packet ({@code "HFXD" + sessionToken(16B) + railId(2B) + streamIdx(1B)}).
 *
 * <p>Eliminates v3 blind {@code accept()} race conditions when opening multiple rails
 * and multiple concurrent streams per rail in parallel.</p>
 */
public final class DataChannelHandshake {
    public static final byte ACK_OK = 1;
    public static final byte ACK_REJECT = 0;

    private DataChannelHandshake() {
    }

    public static final class DataHello {
        public final byte[] sessionToken;
        public final int railId;
        public final int streamIndex;

        public DataHello(byte[] sessionToken, int railId, int streamIndex) {
            this.sessionToken = sessionToken;
            this.railId = railId;
            this.streamIndex = streamIndex;
        }
    }

    public static ByteBuffer encodeClientHello(byte[] sessionToken, int railId, int streamIndex) {
        if (sessionToken == null || sessionToken.length != ProtocolConstants.SESSION_TOKEN_LENGTH) {
            throw new IllegalArgumentException("sessionToken must be 16 bytes");
        }
        ByteBuffer buf = ByteBuffer.allocate(ProtocolConstants.DATA_HELLO_LENGTH);
        buf.put(ProtocolConstants.MAGIC_DATA_BYTES);
        buf.put(sessionToken);
        buf.putShort((short) railId);
        buf.put((byte) streamIndex);
        buf.flip();
        return buf;
    }

    public static DataHello decodeClientHello(ByteBuffer buf) throws IOException {
        if (buf.remaining() < ProtocolConstants.DATA_HELLO_LENGTH) {
            throw new IOException("Truncated HFXD header: " + buf.remaining() + " bytes");
        }
        byte[] magic = new byte[4];
        buf.get(magic);
        if (!Arrays.equals(ProtocolConstants.MAGIC_DATA_BYTES, magic)) {
            throw new IOException("Invalid HFXD magic");
        }
        byte[] token = new byte[ProtocolConstants.SESSION_TOKEN_LENGTH];
        buf.get(token);
        int railId = buf.getShort() & 0xFFFF;
        int streamIdx = buf.get() & 0xFF;
        return new DataHello(token, railId, streamIdx);
    }

    public static boolean tokenMatches(byte[] expected, byte[] actual) {
        return expected != null && actual != null && MessageDigest.isEqual(expected, actual);
    }
}
