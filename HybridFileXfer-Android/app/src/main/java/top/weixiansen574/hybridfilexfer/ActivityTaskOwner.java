package top.weixiansen574.hybridfilexfer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Page-owned work and callbacks. Closing a page never stops its engine session. */
public final class ActivityTaskOwner implements AutoCloseable {
    private final ExecutorService workers;
    private final Set<Task<?>> tasks = new HashSet<>();
    private final Set<Delivery> deliveries = new HashSet<>();
    private final Set<Subscription<?>> subscriptions = new HashSet<>();
    private Executor dispatch;
    private long epoch;
    private boolean closed;

    public ActivityTaskOwner(String name, Executor dispatch) {
        this(pool(name), dispatch);
    }

    ActivityTaskOwner(ExecutorService workers, Executor dispatch) {
        this.workers = workers;
        this.dispatch = dispatch;
    }

    private static ExecutorService pool(String name) {
        AtomicInteger sequence = new AtomicInteger();
        return new ThreadPoolExecutor(0, 4, 0L, TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(), action -> {
                    Thread thread = new Thread(action, name + "-" + sequence.incrementAndGet());
                    thread.setDaemon(false);
                    return thread;
                });
    }

    public synchronized boolean isClosed() { return closed; }
    public synchronized long epoch() { return epoch; }
    synchronized boolean isCurrent(long expected) { return !closed && epoch == expected; }

    void invalidateBinding() {
        ArrayList<Task<?>> old;
        synchronized (this) {
            epoch++;
            old = new ArrayList<>(tasks);
            for (Task<?> task : old) task.clearHandlers();
            for (Subscription<?> subscription : subscriptions) subscription.action = null;
            subscriptions.clear();
            deliveries.removeIf(delivery -> {
                if (!delivery.bound) return false;
                delivery.action = null;
                return true;
            });
        }
        for (Task<?> task : old) task.cancel(true);
    }

    public <T> boolean submit(long expected, Callable<T> operation,
                       Consumer<T> success, Consumer<Exception> failure) {
        Task<T> task;
        synchronized (this) {
            if (!isCurrent(expected)) return false;
            task = new Task<>(expected, operation, success, failure);
            tasks.add(task);
        }
        try {
            workers.execute(task);
            return true;
        } catch (RejectedExecutionException rejected) {
            task.cancel(false);
            post(expected, () -> failure.accept(rejected));
            return false;
        }
    }

    boolean post(long expected, Runnable action) { return send(new Delivery(expected, true, action)); }
    boolean post(Runnable action) { return send(new Delivery(0L, false, action)); }

    Runnable guard(Runnable action) {
        Delivery delivery = new Delivery(0L, false, action);
        synchronized (this) {
            if (closed) delivery.action = null;
            else deliveries.add(delivery);
        }
        return delivery;
    }

    <T> Consumer<T> subscribe(long expected, Consumer<T> action) {
        Subscription<T> subscription = new Subscription<>(expected, action);
        synchronized (this) {
            if (isCurrent(expected)) subscriptions.add(subscription);
            else subscription.action = null;
        }
        return subscription;
    }

    private boolean send(Delivery delivery) {
        Executor target;
        synchronized (this) {
            if (closed || (delivery.bound && epoch != delivery.expected)) {
                delivery.action = null;
                return false;
            }
            deliveries.add(delivery);
            target = dispatch;
        }
        try {
            target.execute(delivery);
            return true;
        } catch (RejectedExecutionException rejected) {
            synchronized (this) {
                deliveries.remove(delivery);
                delivery.action = null;
            }
            return false;
        }
    }

    @Override public void close() {
        ArrayList<Task<?>> old;
        synchronized (this) {
            if (closed) return;
            closed = true;
            epoch++;
            dispatch = null;
            for (Delivery delivery : deliveries) delivery.action = null;
            deliveries.clear();
            for (Subscription<?> subscription : subscriptions) subscription.action = null;
            subscriptions.clear();
            old = new ArrayList<>(tasks);
            for (Task<?> task : old) task.clearHandlers();
        }
        for (Task<?> task : old) task.cancel(true);
        workers.shutdownNow();
    }

    boolean awaitTermination(long timeoutMs) throws InterruptedException {
        return workers.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS);
    }

    private final class Delivery implements Runnable {
        final long expected;
        final boolean bound;
        Runnable action;
        Delivery(long expected, boolean bound, Runnable action) {
            this.expected = expected;
            this.bound = bound;
            this.action = action;
        }
        @Override public void run() {
            Runnable current;
            synchronized (ActivityTaskOwner.this) {
                deliveries.remove(this);
                current = !closed && (!bound || expected == epoch) ? action : null;
                action = null;
            }
            if (current != null) current.run();
        }
    }

    private final class Task<T> extends FutureTask<T> {
        final long expected;
        Consumer<T> success;
        Consumer<Exception> failure;
        Task(long expected, Callable<T> operation, Consumer<T> success, Consumer<Exception> failure) {
            super(operation);
            this.expected = expected;
            this.success = success;
            this.failure = failure;
        }
        void clearHandlers() { success = null; failure = null; }
        @Override protected void done() {
            Consumer<T> onSuccess;
            Consumer<Exception> onFailure;
            synchronized (ActivityTaskOwner.this) {
                tasks.remove(this);
                onSuccess = success;
                onFailure = failure;
                clearHandlers();
            }
            if (isCancelled() || onSuccess == null) return;
            try {
                T result = get();
                post(expected, () -> onSuccess.accept(result));
            } catch (CancellationException ignored) {
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof Error) throw (Error) cause;
                if (cause instanceof InterruptedException) Thread.currentThread().interrupt();
                post(expected, () -> onFailure.accept((Exception) cause));
            }
        }
    }

    private final class Subscription<T> implements Consumer<T> {
        final long expected;
        Consumer<T> action;
        Subscription(long expected, Consumer<T> action) { this.expected = expected; this.action = action; }
        @Override public void accept(T value) {
            synchronized (ActivityTaskOwner.this) {
                if (action == null || !isCurrent(expected)) return;
            }
            post(expected, () -> {
                Consumer<T> current;
                synchronized (ActivityTaskOwner.this) { current = action; }
                if (current != null) current.accept(value);
            });
        }
    }
}
