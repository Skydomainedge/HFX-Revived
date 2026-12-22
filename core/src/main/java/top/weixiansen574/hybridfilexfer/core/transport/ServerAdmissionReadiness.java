package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;

/** Optional platform readiness capability for the core-owned server admission scheduler. */
public interface ServerAdmissionReadiness {
    enum Event {
        LISTENER_READY,
        CONTROL_READY,
        TIMED_OUT
    }

    Event awaitServerAdmission(NetworkChannel listener, ByteChannel controlSocket, long timeoutMs)
            throws IOException;
}
