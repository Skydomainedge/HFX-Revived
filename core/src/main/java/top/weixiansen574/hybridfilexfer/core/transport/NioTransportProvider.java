package top.weixiansen574.hybridfilexfer.core.transport;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;

import top.weixiansen574.hybridfilexfer.core.transport.nio.NioTransportAdapter;

/** Source- and binary-compatible facade for the same-module isolated NIO implementation. */
public final class NioTransportProvider implements TransportProvider, ServerAdmissionReadiness {
    private final NioTransportAdapter delegate = new NioTransportAdapter();

    @Override
    public TransportChannel open() throws IOException {
        return delegate.open();
    }

    @Override
    public TransportListener openListener() throws IOException {
        return delegate.openListener();
    }

    @Override
    public TransportListener adaptListener(NetworkChannel listener) throws IOException {
        return delegate.adaptListener(listener);
    }

    @Override
    public TransportChannel adapt(ByteChannel channel) {
        return delegate.adapt(channel);
    }

    @Override
    public void configureListener(NetworkChannel listener) {
        delegate.configureListener(listener);
    }

    @Override
    public Event awaitServerAdmission(NetworkChannel listener, ByteChannel controlSocket, long timeoutMs)
            throws IOException {
        return delegate.awaitServerAdmission(listener, controlSocket, timeoutMs);
    }
}
