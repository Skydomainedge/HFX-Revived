package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.Closeable;
import java.io.IOException;

/** An owned listener. Closing releases accept and readiness waits without closing published peers. */
public interface TransportListener extends Closeable {
    void bind(int port) throws IOException;

    int localPort() throws IOException;

    boolean isOpen();

    /** Returns a blocking, configured connection; ownership passes to the caller. */
    TransportChannel accept() throws IOException;

    /** Borrows control read ownership for the wait and restores blocking I/O before returning. */
    ServerAdmissionReadiness.Event awaitAdmission(TransportChannel control, long timeoutMs) throws IOException;
}
