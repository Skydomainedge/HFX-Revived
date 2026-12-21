package top.weixiansen574.hybridfilexfer.engine;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator.Task;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class ForegroundServiceLifetimeTest {
    @Test public void timeoutIsTerminalIdempotentAndDoesNotStopANewerLifetime() throws Exception {
        ForegroundServiceLifetime old = new ForegroundServiceLifetime();
        String oldOwner = old.ownerTag();
        AtomicInteger stops = new AtomicInteger();
        AtomicInteger cleanups = new AtomicInteger();
        assertTrue(old.onStart(11));
        assertTrue(old.onStart(12));
        assertFalse(old.onTimeout(11, stops::incrementAndGet, Collections.emptyList()));
        assertFalse(old.isStopping());
        assertEquals(0, stops.get());
        assertTrue(old.onTimeout(12, stops::incrementAndGet,
                Collections.singletonList(new Task("cleanup", cleanups::incrementAndGet))));
        assertTrue(old.isStopping());
        assertFalse(old.onStart(13));
        assertFalse(old.onTimeout(12, stops::incrementAndGet, Collections.emptyList()));
        assertFalse(old.stop(stops::incrementAndGet, Collections.emptyList())); // onDestroy after onTimeout
        ForegroundServiceLifetime replacement = new ForegroundServiceLifetime();
        assertNotEquals(old.ownerTag(), replacement.ownerTag());
        assertEquals(oldOwner, old.ownerTag());
        assertTrue(replacement.onStart(1));
        assertTrue(old.awaitCleanup(1000));
        assertFalse(replacement.isStopping());
        assertEquals(1, stops.get());
        assertEquals(1, cleanups.get());
    }

    @Test public void hungCleanupCannotBlockStopCallerOrOtherResources() throws Exception {
        ForegroundServiceLifetime life = new ForegroundServiceLifetime();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch hungExited = new CountDownLatch(1);
        CountDownLatch independent = new CountDownLatch(1);
        AtomicInteger stopped = new AtomicInteger();
        Thread caller = Thread.currentThread();
        try {
            long start = System.nanoTime();
            life.stop(stopped::incrementAndGet, Arrays.asList(new Task("hung-io", () -> {
                assertNotSame(caller, Thread.currentThread());
                assertTrue(Thread.currentThread().isDaemon());
                try {
                    while (release.getCount() != 0) {
                        try { release.await(); } catch (InterruptedException ignored) { }
                    }
                } finally { hungExited.countDown(); }
            }), new Task("socket", independent::countDown)));
            assertEquals(1, stopped.get());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500);
            assertTrue(independent.await(1, TimeUnit.SECONDS));
            assertTrue(life.awaitCleanup(3500));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500);
        } finally {
            release.countDown();
            assertTrue(hungExited.await(1, TimeUnit.SECONDS));
        }
    }
}
