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
            ServerAdmissionScheduler scheduler = new ServerAdmissionScheduler(listener, new NioTransportProvider());
            peer.connect(listener.getLocalAddress());
            SocketChannel accepted = scheduler.acceptControl();
            assertTrue(accepted.isOpen());

            scheduler.cancel();
            assertFalse(accepted.isOpen());

            try (SocketChannel laterPeer = SocketChannel.open()) {
                laterPeer.connect(listener.getLocalAddress());
                assertThrows(IOException.class, scheduler::acceptControl);
            }
        }
    }

    @Test
    public void publishedSocketOwnershipSurvivesAdmissionCleanup() throws Exception {
        try (ServerSocketChannel listener = listener();
             SocketChannel peer = SocketChannel.open()) {
            ServerAdmissionScheduler scheduler = new ServerAdmissionScheduler(listener, new NioTransportProvider());
            peer.connect(listener.getLocalAddress());
            SocketChannel accepted = scheduler.acceptControl();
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
        try (ServerSocketChannel listener = listener()) {
            ServerAdmissionScheduler scheduler = new ServerAdmissionScheduler(listener, provider);
            IOException error = assertThrows(IOException.class,
                    () -> scheduler.awaitDataAdmission(null, 1));
            assertTrue(error.getMessage().contains("does not support server admission readiness"));
        }
    }

    private static ServerSocketChannel listener() throws IOException {
        ServerSocketChannel listener = ServerSocketChannel.open();
        listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        return listener;
    }
}
