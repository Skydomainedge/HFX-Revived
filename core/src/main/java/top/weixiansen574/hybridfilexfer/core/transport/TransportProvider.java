package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;

/** Platform connection creation and adoption. Adoption transfers no additional ownership. */
public interface TransportProvider {
    enum ServerAdmissionEvent {
        LISTENER_READY,
        CONTROL_READY,
        TIMED_OUT
    }

    TransportChannel open() throws IOException;

    /** Returns null for channels without the platform readiness capability. */
    TransportChannel adapt(ByteChannel channel);

    /** Compatibility boundary for the server's existing multi-rail accept scheduler. */
    void configureListener(NetworkChannel listener);

    /** Waits for either a new control connection or data admission to be aborted by control input. */
    default ServerAdmissionEvent awaitServerAdmission(NetworkChannel listener,
                                                       ByteChannel controlSocket,
                                                       long timeoutMs) throws IOException {
        return NioServerAdmissionScheduler.await(listener,
                controlSocket, timeoutMs);
    }
}
