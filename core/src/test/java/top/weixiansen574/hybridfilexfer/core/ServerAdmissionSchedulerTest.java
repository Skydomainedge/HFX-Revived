package top.weixiansen574.hybridfilexfer.core;

import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;

import top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider;
import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ServerAdmissionSchedulerTest {
    @Test(timeout = 3500)
    public void cancellationClosesPendingSocketsAndRejectsLaterAccepts() throws Exception {
        try (ServerSocketChannel listener = listener();
             SocketChannel peer = SocketChannel.open()) {
            ServerAdmissionScheduler scheduler = new ServerAdmissionScheduler(
                    new NioTransportProvider().adaptListener(listener));
            peer.connect(listener.getLocalAddress());
            TransportChannel accepted = scheduler.acceptControl();
            assertTrue(accepted.isOpen());

            scheduler.cancel();
            assertFalse(accepted.isOpen());
            assertFalse(listener.isOpen());
            assertThrows(IOException.class, scheduler::acceptControl);
        }
    }

    @Test
    public void publishedSocketOwnershipSurvivesAdmissionCleanup() throws Exception {
        try (ServerSocketChannel listener = listener();
             SocketChannel peer = SocketChannel.open()) {
            ServerAdmissionScheduler scheduler = new ServerAdmissionScheduler(
                    new NioTransportProvider().adaptListener(listener));
            peer.connect(listener.getLocalAddress());
            TransportChannel accepted = scheduler.acceptControl();
            scheduler.publishAccepted();
            scheduler.cancel();
            assertTrue(accepted.isOpen());
            accepted.close();
        }
    }

    @Test
    public void providerWithoutReadinessFailsExplicitlyInsteadOfSelectingNio() throws Exception {
        TransportProvider provider = new TransportProvider() {
            @Override public TransportChannel open() { throw new UnsupportedOperationException(); }
            @Override public TransportChannel adapt(java.nio.channels.ByteChannel channel) { return null; }
            @Override public void configureListener(java.nio.channels.NetworkChannel listener) { }
        };
        IOException error = assertThrows(IOException.class, provider::openListener);
        assertTrue(error.getMessage().contains("does not support server listeners"));
        try (ServerSocketChannel listener = listener()) {
            assertThrows(IOException.class, () -> provider.adaptListener(listener));
        }
    }

    private static ServerSocketChannel listener() throws IOException {
        ServerSocketChannel listener = ServerSocketChannel.open();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return listener;
    }
}
