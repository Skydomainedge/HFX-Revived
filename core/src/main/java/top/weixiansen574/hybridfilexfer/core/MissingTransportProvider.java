package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;

import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;

/** Compatibility sentinel for legacy constructors that do not supply a platform transport. */
final class MissingTransportProvider implements TransportProvider {
    private static final String MESSAGE = "A platform TransportProvider must be injected";

    @Override
    public TransportChannel open() throws IOException {
        throw new IOException(MESSAGE);
    }

    @Override
    public TransportChannel adapt(ByteChannel channel) {
        return null;
    }

    @Override
    public void configureListener(NetworkChannel listener) {
        throw new IllegalStateException(MESSAGE);
    }
}
