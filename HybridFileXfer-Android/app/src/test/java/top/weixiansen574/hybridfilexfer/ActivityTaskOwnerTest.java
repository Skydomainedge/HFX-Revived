package top.weixiansen574.hybridfilexfer;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ActivityTaskOwnerTest {
    private static final class Ui implements Executor {
        final Queue<Runnable> queued = new java.util.concurrent.ConcurrentLinkedQueue<>();
        @Override public void execute(Runnable action) { queued.add(action); }
        void drain() { for (Runnable action; (action = queued.poll()) != null;) action.run(); }
    }

    private static final class ManualWorkers extends AbstractExecutorService {
        final Queue<Runnable> queued = new ArrayDeque<>();
        boolean stopped;
        @Override public void execute(Runnable action) {
            if (stopped) throw new java.util.concurrent.RejectedExecutionException();
            queued.add(action);
        }
        void drain() { for (Runnable action; (action = queued.poll()) != null;) action.run(); }
        @Override public void shutdown() { stopped = true; }
        @Override public List<Runnable> shutdownNow() {
            stopped = true;
            List<Runnable> old = new ArrayList<>(queued);
            queued.clear();
            return old;
        }
        @Override public boolean isShutdown() { return stopped; }
        @Override public boolean isTerminated() { return stopped && queued.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }
    }

    @Test public void resultArrivesOnlyOnUiAndQueuedResultDiesWithOldPage() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui);
        AtomicInteger result = new AtomicInteger();
        assertTrue(owner.submit(owner.epoch(), () -> 7, result::set, e -> fail()));
        workers.drain(); assertEquals(0, result.get());
        owner.close(); ui.drain(); assertEquals(0, result.get());
    }

    @Test public void replacementAfterRotationHasIndependentResults() {
        Ui ui = new Ui(); ManualWorkers oldWorkers = new ManualWorkers();
        ActivityTaskOwner old = new ActivityTaskOwner(oldWorkers, ui);
        AtomicInteger oldResult = new AtomicInteger(), newResult = new AtomicInteger();
        old.submit(old.epoch(), () -> 1, oldResult::set, e -> fail());
        oldWorkers.drain(); old.close();
        ManualWorkers newWorkers = new ManualWorkers();
        try (ActivityTaskOwner replacement = new ActivityTaskOwner(newWorkers, ui)) {
            replacement.submit(replacement.epoch(), () -> 2, newResult::set, e -> fail());
            newWorkers.drain(); ui.drain();
            assertEquals(0, oldResult.get()); assertEquals(2, newResult.get());
        }
    }

    @Test public void destroyedPageCancelsQueuedCommandsBeforeTheirSideEffects() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui);
        AtomicInteger commands = new AtomicInteger();
        owner.submit(owner.epoch(), commands::incrementAndGet, ignored -> fail(), e -> fail());
        owner.close(); workers.drain(); ui.drain(); assertEquals(0, commands.get());
        assertFalse(owner.submit(owner.epoch(), commands::incrementAndGet, ignored -> fail(), e -> fail()));
        assertEquals(0, commands.get());
    }

    @Test public void bindingLossRejectsOldTasksEventsAndAlreadyQueuedSuccess() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        try (ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui)) {
            long oldBinding = owner.epoch(); AtomicInteger result = new AtomicInteger();
            owner.submit(oldBinding, () -> 1, result::set, e -> fail()); workers.drain();
            owner.post(oldBinding, () -> result.set(2));
            owner.invalidateBinding(); ui.drain(); assertEquals(0, result.get());
            assertFalse(owner.submit(oldBinding, () -> 3, result::set, e -> fail()));
            assertFalse(owner.post(oldBinding, () -> result.set(4)));
            owner.submit(owner.epoch(), () -> 5, result::set, e -> fail());
            workers.drain(); ui.drain(); assertEquals(5, result.get());
        }
    }

    @Test public void cameraAndDelayedCallbacksSurviveRebindButNotDestroy() throws Exception {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui);
        AtomicInteger frames = new AtomicInteger();
        Runnable cameraReady = owner.guard(frames::incrementAndGet);
        owner.invalidateBinding(); cameraReady.run(); assertEquals(1, frames.get());
        Runnable lateReset = owner.guard(frames::incrementAndGet);
        owner.post(frames::incrementAndGet); owner.close(); lateReset.run(); ui.drain();
        assertEquals(1, frames.get());
        java.lang.reflect.Field action = lateReset.getClass().getDeclaredField("action");
        action.setAccessible(true); assertNull(action.get(lateReset));
    }

    @Test public void workerRejectionReturnsOneFailureOnUiWithoutThrowing() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers(); workers.shutdown();
        try (ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui)) {
            AtomicInteger failures = new AtomicInteger();
            assertFalse(owner.submit(owner.epoch(), () -> 1, ignored -> fail(), error -> {
                assertTrue(error instanceof java.util.concurrent.RejectedExecutionException);
                failures.incrementAndGet();
            }));
            assertEquals(0, failures.get()); ui.drain(); assertEquals(1, failures.get());
        }
    }

    @Test public void rejectedFailureAndLateProviderCallbackAreDroppedAfterDestroy() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers(); workers.shutdown();
        ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui);
        owner.submit(owner.epoch(), () -> 1, ignored -> fail(), error -> fail());
        Runnable provider = owner.guard(() -> fail("late provider must not bind camera"));
        owner.close(); ui.drain(); provider.run();
    }

    @Test public void operationFailureIdentityIsPreservedAndUiDispatchRejectionIsContained() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        try (ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui)) {
            Exception original = new java.io.IOException("private message");
            AtomicReference<Exception> received = new AtomicReference<>();
            owner.submit(owner.epoch(), () -> { throw original; }, ignored -> fail(), received::set);
            workers.drain(); ui.drain(); assertSame(original, received.get());
        }
        try (ActivityTaskOwner owner = new ActivityTaskOwner(new ManualWorkers(), action -> {
            throw new java.util.concurrent.RejectedExecutionException();
        })) {
            assertFalse(owner.post(() -> fail()));
        }
    }

    @Test public void interruptionIsNotConvertedToSuccessOrSilentlyConsumed() {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        try (ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui)) {
            InterruptedException interrupted = new InterruptedException();
            AtomicReference<Exception> error = new AtomicReference<>();
            owner.submit(owner.epoch(), () -> { throw interrupted; }, ignored -> fail(), error::set);
            workers.drain(); assertTrue(Thread.currentThread().isInterrupted());
            Thread.interrupted(); ui.drain(); assertSame(interrupted, error.get());
        } finally { Thread.interrupted(); }
    }

    @Test public void closeInterruptsActiveNonDaemonWorkerWithinBudget() throws Exception {
        Ui ui = new Ui(); ActivityTaskOwner owner = new ActivityTaskOwner("owner-test", ui);
        CountDownLatch started = new CountDownLatch(1), exited = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Thread> worker = new AtomicReference<>();
        owner.submit(owner.epoch(), () -> {
            worker.set(Thread.currentThread()); started.countDown();
            try { new CountDownLatch(1).await(); return 1; }
            catch (InterruptedException stopped) { interrupted.set(true); throw stopped; }
            finally { exited.countDown(); }
        }, ignored -> fail(), e -> fail());
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS)); assertFalse(worker.get().isDaemon());
            long start = System.nanoTime(); owner.close();
            assertTrue(exited.await(1, TimeUnit.SECONDS)); assertTrue(owner.awaitTermination(2500));
            worker.get().join(500);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500);
            assertFalse(worker.get().isAlive()); assertTrue(interrupted.get());
            ui.drain();
        } finally { owner.close(); }
    }

    @Test public void uninterruptibleCallCannotUpdateOldUiAndIsNotClaimedTerminated() throws Exception {
        Ui ui = new Ui(); ActivityTaskOwner owner = new ActivityTaskOwner("blocked-test", ui);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        owner.submit(owner.epoch(), () -> {
            started.countDown();
            while (release.getCount() != 0) {
                try { release.await(); } catch (InterruptedException ignored) { }
            }
            return 1;
        }, ignored -> fail("cancelled call delivered result"), e -> fail());
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS)); long start = System.nanoTime();
            owner.close(); assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start) < 500);
            assertFalse(owner.awaitTermination(10));
        } finally {
            release.countDown(); owner.close(); assertTrue(owner.awaitTermination(2500)); ui.drain();
        }
    }

    @Test public void bindingLossInterruptsOldWorkerAndNewBindingCanExecute() throws Exception {
        Ui ui = new Ui(); ActivityTaskOwner owner = new ActivityTaskOwner("rebind-test", ui);
        CountDownLatch entered = new CountDownLatch(1), exited = new CountDownLatch(1), next = new CountDownLatch(1);
        try {
            owner.submit(owner.epoch(), () -> {
                entered.countDown();
                try { new CountDownLatch(1).await(); return 0; } finally { exited.countDown(); }
            }, ignored -> fail(), error -> fail());
            assertTrue(entered.await(1, TimeUnit.SECONDS)); owner.invalidateBinding();
            assertTrue(exited.await(1, TimeUnit.SECONDS));
            owner.submit(owner.epoch(), () -> { next.countDown(); return 2; }, ignored -> { }, error -> fail());
            assertTrue(next.await(1, TimeUnit.SECONDS));
        } finally { owner.close(); assertTrue(owner.awaitTermination(2500)); ui.drain(); }
    }

    @Test public void binderSubscriptionClearsPageHandlerOnRebindAndDestroy() throws Exception {
        Ui ui = new Ui(); ManualWorkers workers = new ManualWorkers();
        ActivityTaskOwner owner = new ActivityTaskOwner(workers, ui);
        AtomicInteger events = new AtomicInteger();
        java.util.function.Consumer<Integer> old = owner.subscribe(owner.epoch(), events::set);
        old.accept(1); ui.drain(); assertEquals(1, events.get());
        old.accept(2); owner.invalidateBinding(); ui.drain(); old.accept(3); ui.drain();
        assertEquals(1, events.get());
        java.lang.reflect.Field action = old.getClass().getDeclaredField("action");
        action.setAccessible(true); assertNull(action.get(old));
        java.util.function.Consumer<Integer> current = owner.subscribe(owner.epoch(), events::set);
        current.accept(4); ui.drain(); assertEquals(4, events.get());
        owner.close(); assertNull(action.get(current)); current.accept(5); ui.drain();
        assertEquals(4, events.get());
    }

    @Test public void workerCapacityIsBoundedAndSaturationReportsRejection() throws Exception {
        Ui ui = new Ui(); ActivityTaskOwner owner = new ActivityTaskOwner("capacity-test", ui);
        CountDownLatch started = new CountDownLatch(4), release = new CountDownLatch(1);
        AtomicInteger rejected = new AtomicInteger();
        try {
            for (int i = 0; i < 4; i++) {
                assertTrue(owner.submit(owner.epoch(), () -> {
                    started.countDown(); release.await(); return 1;
                }, ignored -> { }, e -> fail()));
            }
            assertTrue(started.await(1, TimeUnit.SECONDS));
            assertFalse(owner.submit(owner.epoch(), () -> 9, ignored -> fail(), error -> {
                assertTrue(error instanceof java.util.concurrent.RejectedExecutionException);
                rejected.incrementAndGet();
            }));
            ui.drain(); assertEquals(1, rejected.get());
        } finally { release.countDown(); owner.close(); assertTrue(owner.awaitTermination(2500)); ui.drain(); }
    }
}
