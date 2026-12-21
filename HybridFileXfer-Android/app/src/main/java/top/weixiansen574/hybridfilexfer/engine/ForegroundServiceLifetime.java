package top.weixiansen574.hybridfilexfer.engine;

import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator;
import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator.Task;

/** One terminal lifetime per Service instance; cleanup never calls back into a new instance. */
final class ForegroundServiceLifetime {
    private volatile boolean stopping;
    private int latestStartId;
    private final CountDownLatch finished = new CountDownLatch(1);
    private final String ownerTag = "hfx-engine-" + UUID.randomUUID();

    String ownerTag() {
        return ownerTag;
    }

    synchronized boolean onStart(int startId) {
        if (stopping) return false;
        latestStartId = startId;
        return true;
    }

    boolean isStopping() {
        return stopping;
    }

    synchronized boolean onTimeout(int startId, Runnable stopImmediately, List<Task> cleanup) {
        if (startId != latestStartId) return false;
        return stop(stopImmediately, cleanup);
    }

    synchronized boolean stop(Runnable stopImmediately, List<Task> cleanup) {
        if (stopping) return false;
        stopping = true;
        // Stop the Android started-service lifetime before waiting for any I/O or Binder cleanup.
        try {
            stopImmediately.run();
        } finally {
            List<Task> ownedTasks = List.copyOf(cleanup);
            Thread worker = new Thread(() -> {
                try {
                    // Parallel teardown shares a single two-second deadline (including hung tasks).
                    new BoundedShutdownCoordinator().shutdown(Collections.emptyList(), ownedTasks);
                } finally {
                    finished.countDown();
                }
            }, "hfx-service-cleanup");
            worker.setDaemon(true);
            worker.start();
        }
        return true;
    }

    boolean awaitCleanup(long timeoutMs) throws InterruptedException {
        return finished.await(timeoutMs, TimeUnit.MILLISECONDS);
    }
}
