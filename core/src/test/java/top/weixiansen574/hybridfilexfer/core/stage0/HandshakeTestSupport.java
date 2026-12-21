package top.weixiansen574.hybridfilexfer.core.stage0;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

/** Counts actual control input so a native blocked read identifies a protocol byte boundary. */
final class HandshakeTestSupport {
    static final long BUDGET = TimeUnit.MILLISECONDS.toNanos(3500);

    static final class Input implements ByteChannel {
        final SocketChannel socket;
        volatile long consumed;
        Input(SocketChannel socket) { this.socket = socket; }
        @Override public int read(ByteBuffer dst) throws IOException {
            int count = socket.read(dst);
            if (count > 0) consumed += count;
            return count;
        }
        @Override public int write(ByteBuffer src) throws IOException { return socket.write(src); }
        @Override public boolean isOpen() { return socket.isOpen(); }
        @Override public void close() throws IOException { socket.close(); }
    }

    static boolean hasFrame(Thread thread, String type, String method) {
        for (StackTraceElement frame : thread.getStackTrace())
            if (frame.getClassName().equals(type) && frame.getMethodName().equals(method)) return true;
        return false;
    }

    static void awaitRead(Thread thread, String type, String method) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            if (hasFrame(thread, type, method)
                    && (nativeRead(thread) || selectorWait(thread))) return;
            Thread.sleep(2);
        } while (thread.isAlive() && System.nanoTime() < end);
        fail("missing blocked production read " + type + "." + method);
    }

    private static boolean selectorWait(Thread thread) {
        boolean selector = false, nativeFrame = false;
        for (StackTraceElement frame : thread.getStackTrace()) {
            selector |= frame.getClassName().startsWith("sun.nio.ch.")
                    && frame.getClassName().contains("Selector") && frame.getMethodName().equals("select");
            nativeFrame |= frame.isNativeMethod();
        }
        return selector && nativeFrame;
    }

    static boolean nativeRead(Thread thread) {
        boolean socketRead = false;
        boolean nativeFrame = false;
        for (StackTraceElement frame : thread.getStackTrace()) {
            socketRead |= frame.getClassName().equals("sun.nio.ch.SocketChannelImpl")
                    && frame.getMethodName().equals("read");
            nativeFrame |= frame.isNativeMethod();
        }
        return socketRead && nativeFrame;
    }

    static void join(Thread thread, long end) throws InterruptedException {
        long remaining = end - System.nanoTime();
        assertTrue("shared 3500ms deadline expired", remaining > 0);
        TimeUnit.NANOSECONDS.timedJoin(thread, remaining);
        assertFalse("worker did not exit", thread.isAlive());
    }

    static void joinGroup(ThreadGroup group, long end) throws InterruptedException {
        Thread[] threads = new Thread[Math.max(16, group.activeCount() * 2 + 8)];
        int count = group.enumerate(threads, true);
        assertTrue("thread enumeration overflow", count < threads.length);
        for (int i = 0; i < count; i++) join(threads[i], end);
        assertEquals("fixture worker group must be silent", 0, group.enumerate(threads, true));
    }

    static void peerClosed(Socket socket, long end) throws IOException {
        assertFalse("peer must remain open until shutdown observation completes", socket.isClosed());
        socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())));
        try {
            // Consume only protocol replies that precede the server's shutdown EOF.
            while (socket.getInputStream().read() != -1) { }
        } catch (SocketException reset) {
            // A connected loopback peer may observe RST instead of EOF when replies are unread.
            assertTrue("unexpected socket failure: " + reset, reset.getMessage() != null
                    && reset.getMessage().toLowerCase(java.util.Locale.ROOT).contains("reset"));
        }
        assertTrue("shutdown and peer EOF/RST exceeded 3500ms", System.nanoTime() <= end);
    }
}
