package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;

/** Platform connection creation and adoption. Adoption transfers no additional ownership. */
public interface TransportProvider {
    TransportChannel open() throws IOException;

    /** Server capability is explicit; client-only providers never select an implicit transport. */
    default TransportListener openListener() throws IOException {
        throw new IOException("Transport provider does not support server listeners");
    }

    /** Compatibility only: borrows a caller-supplied listener, without creating or binding one. */
    default TransportListener adaptListener(NetworkChannel listener) throws IOException {
        throw new IOException("Transport provider does not support listener adoption");
    }

    /** Returns null for channels without the platform readiness capability. */
    TransportChannel adapt(ByteChannel channel);

    /** Compatibility boundary for the server's existing multi-rail accept scheduler. */
    void configureListener(NetworkChannel listener);
}
