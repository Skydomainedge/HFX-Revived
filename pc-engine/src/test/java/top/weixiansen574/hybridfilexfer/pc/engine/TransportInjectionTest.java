package top.weixiansen574.hybridfilexfer.pc.engine;

import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.channels.ByteChannel;
import java.nio.channels.NetworkChannel;
import java.util.concurrent.atomic.AtomicInteger;

import top.weixiansen574.hybridfilexfer.core.callback.ConnectServerCallback;
import top.weixiansen574.hybridfilexfer.core.transport.TransportChannel;
import top.weixiansen574.hybridfilexfer.core.transport.TransportProvider;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkHFXClient;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class TransportInjectionTest {
    @Test
    public void jdkClientActuallyUsesInjectedConnectionFactoryAndReportsFailure() throws Exception {
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        TransportProvider provider = new TransportProvider() {
            @Override public TransportChannel open() throws IOException {
                opens.incrementAndGet();
                throw new IOException("synthetic transport failure");
            }
            @Override public TransportChannel adapt(ByteChannel channel) { throw new AssertionError("unexpected adapt"); }
            @Override public void configureListener(NetworkChannel listener) { throw new AssertionError("unexpected listen"); }
        };
        ConnectServerCallback callback = (ConnectServerCallback) Proxy.newProxyInstance(
                ConnectServerCallback.class.getClassLoader(), new Class<?>[]{ConnectServerCallback.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("onConnectControlFailed")) { failures.incrementAndGet(); }
                    return null;
                });
        JdkHFXClient client = new JdkHFXClient("127.0.0.1", 1, ".", null, provider);
        assertFalse(client.connect(callback));
        assertEquals(1, opens.get());
        assertEquals(1, failures.get());
        client.requestShutdown();
    }
}
