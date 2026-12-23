package top.weixiansen574.hybridfilexfer.core.stage0;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import top.weixiansen574.hybridfilexfer.core.HFXService;
import top.weixiansen574.hybridfilexfer.core.TransferConnection;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Monotonic observations: absent endpoints remain null, including in aggregate statistics. */
final class Stage0TimelineSupport {
    static final boolean FULL = Boolean.getBoolean("hfx.stage0.timeline.full");
    static final long TERMINAL_MS = FULL ? 2500 : 100;
    static final long QUIET_MS = FULL ? 3500 : 150;
    static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    static final String HEAD = "51e8850325426e3a3261547dce9d27cf4c012c42";
    private static final String HISTORICAL_MANIFEST = "/stage0-history/jvm_193359.json";
    private static final String HISTORICAL_MANIFEST_SHA =
            "b4b316da3adfc04c4288a23ff7c340ffa518abe91e41752cc464eaea0884d876";
    private static final String HISTORICAL_FIXTURE_PREFIX = "core/src/test/java/top/weixiansen574/hybridfilexfer/core/stage0/";
    private static final String HANDSHAKE_FIXTURE = HISTORICAL_FIXTURE_PREFIX + "Stage0HandshakeLifecycleTest.java";
    // The handshake snapshot was preserved in Git (25b53bf) and is absent from the JVM manifest.
    private static final String HANDSHAKE_FIXTURE_SHA =
            "e7d5939b186869613706c187b256492c6a6bbf43822019c3018d9a6f84570c80";
    private static final Map<String, String> HISTORICAL_RESOURCES = historicalResources();
    private static final AtomicInteger IDS = new AtomicInteger();
    private Stage0TimelineSupport() { }

    private static final class Checkout {
        static final File REPO = Stage0BenchmarkSupport.REPO;
        static final Path OUTPUT = REPO.toPath().resolve("core/build/stage0-timeline/" + (FULL ? "full" : "smoke")
                + "/run-" + java.util.UUID.randomUUID());
    }

    static Map<String, Object> map(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        return result;
    }
    static double ms(long nanos) { return nanos / 1000000.0; }
    static long after(long start, long millis) { return start + TimeUnit.MILLISECONDS.toNanos(millis); }
    static void await(BooleanSupplier condition, long millis) {
        long deadline = after(System.nanoTime(), millis);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) LockSupport.parkNanos(1000000);
        assertTrue("fixture did not reach its declared injection point", condition.getAsBoolean());
    }
    static Thread start(ThreadGroup group, Runnable action, String name) {
        Thread thread = new Thread(group, action, name); thread.setDaemon(true); thread.start(); return thread;
    }
    static <T> T inGroup(Workers workers, Callable<T> action) throws Exception {
        FutureTask<T> call = new FutureTask<>(action);
        start(workers.group, call, "timeline-fixture-construction");
        return call.get(10, TimeUnit.SECONDS);
    }
    static void joinUntil(Thread thread, long deadline) throws InterruptedException {
        long remaining = deadline - System.nanoTime();
        if (thread != null && thread.isAlive() && remaining > 0) thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
        if (thread != null) assertFalse("worker leaked after external cleanup: " + thread.getName(), thread.isAlive());
    }
    static Object field(Object value, Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name); field.setAccessible(true); return field.get(value);
    }

    static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
        final AtomicLong firstEntry = new AtomicLong();
        void block() {
            firstEntry.compareAndSet(0, System.nanoTime()); entered.countDown();
            boolean interrupted = false;
            try {
                while (released.getCount() != 0) {
                    try { released.await(); }
                    catch (InterruptedException ignored) { interrupted = true; }
                }
            } finally { if (interrupted) Thread.currentThread().interrupt(); }
        }
        void release() { released.countDown(); }
    }

    static final class Terminal {
        final AtomicLong failureNs = new AtomicLong(), successNs = new AtomicLong();
        final AtomicInteger failureCount = new AtomicInteger(), successCount = new AtomicInteger(), channelErrors = new AtomicInteger();
        volatile String callback;
        volatile Runnable progress = () -> { };
        TransferFileCallback callback() {
            return (TransferFileCallback) Proxy.newProxyInstance(TransferFileCallback.class.getClassLoader(),
                    new Class<?>[]{TransferFileCallback.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if ("onFileDownloading".equals(name)) progress.run();
                        else if ("onComplete".equals(name)) { successNs.compareAndSet(0, System.nanoTime()); successCount.incrementAndGet(); }
                        else if ("onIncomplete".equals(name) || "onReadFileError".equals(name) || "onWriteFileError".equals(name)) fail(name);
                        else if ("onChannelError".equals(name)) channelErrors.incrementAndGet();
                        return null;
                    });
        }
        void fail(String name) {
            if (failureNs.compareAndSet(0, System.nanoTime())) callback = name;
            failureCount.incrementAndGet();
        }
        Map<String, Object> snapshot() {
            return map("failure_ns", nullable(failureNs.get()), "success_ns", nullable(successNs.get()),
                    "failure_callbacks", failureCount.get(), "success_callbacks", successCount.get(),
                    "channel_errors", channelErrors.get(), "failure_callback", callback);
        }
    }
    static Long nullable(long value) { return value == 0 ? null : value; }

    static final class Workers implements AutoCloseable {
        final ThreadGroup group = new ThreadGroup("stage0-timeline-" + IDS.incrementAndGet());
        final Map<Long, Thread> seen = new LinkedHashMap<>();
        private final Thread observer;
        private volatile boolean stopped;
        private volatile long closeStartNs, quietAtNs, quietConfirmedNs;
        Workers() {
            observer = start(null, () -> {
                while (!stopped) {
                    capture();
                    if (closeStartNs != 0) {
                        long now = System.nanoTime();
                        if (live(false).isEmpty()) {
                            if (quietAtNs == 0) quietAtNs = now;
                            if (now - quietAtNs >= TimeUnit.MILLISECONDS.toNanos(20)) quietConfirmedNs = now;
                        } else { quietAtNs = 0; quietConfirmedNs = 0; }
                    }
                    LockSupport.parkNanos(500000);
                }
                capture();
            }, "timeline-observer");
        }
        synchronized void capture() {
            Thread[] threads = new Thread[Math.max(64, group.activeCount() * 2 + 16)];
            int count = group.enumerate(threads, true);
            for (int i = 0; i < count; i++) if (threads[i] != null) seen.put(threads[i].getId(), threads[i]);
        }
        synchronized void retain(Thread thread) { if (thread != null) seen.put(thread.getId(), thread); }
        void retainService(HFXService service) throws Exception {
            retain((Thread) field(service, HFXService.class, "activeReadThread"));
            Object value = field(service, HFXService.class, "activeTransferThreads");
            for (Object thread : (List<?>) value) retain((Thread) thread);
            capture();
        }
        private static boolean infrastructure(Thread thread) { return thread.getName().startsWith("stage0-rail-"); }
        synchronized List<Thread> live(boolean infrastructure) {
            capture(); List<Thread> result = new ArrayList<>();
            for (Thread thread : seen.values()) if (thread.isAlive() && infrastructure(thread) == infrastructure) result.add(thread);
            return result;
        }
        void beginClose(long shutdownStart) { closeStartNs = shutdownStart; }
        Map<String, Object> observeQuiet(long shutdownStart, long budgetMs) {
            long deadline = after(shutdownStart, budgetMs), candidate = 0, confirmed = 0;
            while (System.nanoTime() < deadline) {
                if (quietConfirmedNs != 0) break;
                LockSupport.parkNanos(1000000);
            }
            if (quietConfirmedNs != 0 && quietConfirmedNs <= deadline) { candidate = quietAtNs; confirmed = quietConfirmedNs; }
            return map("start_ns", shutdownStart, "end_ns", confirmed == 0 ? null : candidate,
                    "confirmed_until_ns", nullable(confirmed), "elapsed_ms", confirmed == 0 ? null : ms(candidate - shutdownStart),
                    "observation_end_ns", System.nanoTime(), "budget_ms", budgetMs,
                    "missing_reason", confirmed == 0 ? "PRODUCT_WORKERS_ALIVE_AT_DEADLINE" : null,
                    "observer_independent_during_api", true,
                    "workers_alive", describe(live(false), true), "infrastructure_alive", describe(live(true), false),
                    "observed_workers", observed());
        }
        synchronized List<Map<String, Object>> observed() { return describe(new ArrayList<>(seen.values()), false); }
        private static List<Map<String, Object>> describe(List<Thread> threads, boolean stacks) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Thread thread : threads) {
                List<String> stack = new ArrayList<>();
                if (stacks) for (StackTraceElement frame : thread.getStackTrace()) {
                    if (stack.size() >= 16) break;
                    stack.add(frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber());
                }
                result.add(map("id", thread.getId(), "name", thread.getName(), "daemon", thread.isDaemon(),
                        "alive", thread.isAlive(), "state", thread.getState().name(), "stack", stack));
            }
            return result;
        }
        void cleanupJoin() throws InterruptedException {
            long deadline = after(System.nanoTime(), 3500);
            List<Thread> snapshot;
            synchronized (this) { capture(); snapshot = new ArrayList<>(seen.values()); }
            for (Thread worker : snapshot) joinUntil(worker, deadline);
            assertTrue("unobserved worker appeared during cleanup", live(false).isEmpty() && live(true).isEmpty());
        }
        @Override public void close() throws InterruptedException { stopped = true; joinUntil(observer, after(System.nanoTime(), 3500)); }
    }

    static Map<String, Object> resources(HFXService... services) throws Exception {
        List<Map<String, Object>> result = new ArrayList<>();
        for (HFXService service : services) {
            int openData = 0;
            Object value = field(service, HFXService.class, "connections");
            if (value != null) for (Object connection : (List<?>) value) if (connection != null && ((TransferConnection) connection).channel.isOpen()) openData++;
            result.add(map("java_pool_buffers", service.getAllocatedBufferCount(), "open_data_channels", openData,
                    "control_alive", service.isControlSessionAlive()));
        }
        return map("observed_ns", System.nanoTime(), "services", result, "global_direct_memory_bytes", Stage0BenchmarkSupport.directBytes(),
                "native_unreleased", null, "native_missing_reason", "JAVA_ONLY_NO_JNI_ALLOCATION_LEDGER");
    }

    static void write(Path file, Object value) throws Exception {
        Path root = Checkout.REPO.toPath().resolve("core/build/stage0-timeline").toAbsolutePath().normalize();
        Path destination = file.toAbsolutePath().normalize(); assertTrue(destination.startsWith(root));
        Files.createDirectories(destination.getParent());
        Files.write(destination, (JSON.toJson(value) + "\n").getBytes(StandardCharsets.UTF_8));
    }
    static void deleteDataset(Path directory) throws Exception {
        Path root = Checkout.OUTPUT.toAbsolutePath().normalize();
        assertTrue(directory.toAbsolutePath().normalize().startsWith(root));
        try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
            Path[] ordered = paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new);
            for (Path path : ordered) Files.delete(path);
        }
    }
    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static Map<String, String> historicalResources() {
        Map<String, String> resources = new LinkedHashMap<>();
        for (String name : new String[]{"Stage0AdmissionShutdownTest.java", "Stage0CoreP0DefectBaselineTest.java",
                "Stage0HandshakeLifecycleTest.java", "Stage0MonitorRecording.java", "Stage0PcControlBridge.java"}) {
            resources.put(HISTORICAL_FIXTURE_PREFIX + name, "/stage0-history/core20-original-inputs/" + name + ".txt");
        }
        return Collections.unmodifiableMap(resources);
    }
    private static byte[] readHistoricalResource(String resource, Function<String, InputStream> openResource)
            throws Exception {
        try (InputStream input = openResource.apply(resource)) {
            assertTrue("missing fixed historical input: " + resource, input != null);
            return input.readAllBytes();
        }
    }
    static Map<String, Object> baseline() throws Exception {
        return baseline(Stage0TimelineSupport.class::getResourceAsStream);
    }
    static Map<String, Object> baseline(Function<String, InputStream> openResource) throws Exception {
        byte[] manifest = readHistoricalResource(HISTORICAL_MANIFEST, openResource);
        String manifestSha = sha(manifest);
        assertEquals("frozen fixture changed: " + HISTORICAL_MANIFEST, HISTORICAL_MANIFEST_SHA, manifestSha);
        JsonObject snapshot = JSON.fromJson(new String(manifest, StandardCharsets.UTF_8), JsonObject.class);
        assertEquals(HEAD, snapshot.get("git_sha").getAsString());
        JsonObject fixtures = snapshot.getAsJsonObject("fixtures"); assertEquals(28, fixtures.size());
        Map<String, Object> identities = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : HISTORICAL_RESOURCES.entrySet()) {
            String file = entry.getKey();
            String resource = entry.getValue();
            String expected;
            if (HANDSHAKE_FIXTURE.equals(file)) {
                expected = HANDSHAKE_FIXTURE_SHA;
            } else {
                JsonPrimitive checksum = fixtures.getAsJsonPrimitive(file);
                assertNotNull("historical mapping absent from frozen manifest: " + file, checksum);
                expected = checksum.getAsString();
            }
            String historical = sha(readHistoricalResource(resource, openResource));
            assertEquals("frozen fixture changed: " + resource, expected, historical);
            identities.put(file, map("expected_sha256", expected, "historical_input_sha256", historical,
                    "historical_original_resource", resource));
        }
        // The full manifest records provenance for 28 files. Only bundled snapshots are verified here.
        return map("historical_baseline_git_sha", HEAD, "historical_baseline_branch", snapshot.get("branch").getAsString(),
                "historical_manifest_sha256", manifestSha, "historical_fixture_count", fixtures.size(),
                "historical_original_resource_count", HISTORICAL_RESOURCES.size(),
                "fixture_identities", identities,
                "historical_command_exit", snapshot.get("exit_code").getAsInt(),
                "current_run_is_historical_baseline", false);
    }
    static Map<String, Object> environment() throws Exception {
        Map<String, Object> result = baseline();
        result.put("current_git_sha", Stage0BenchmarkSupport.command("git", "rev-parse", "HEAD").trim());
        Path repo = Checkout.REPO.toPath();
        Map<String, String> sourceHashes = new LinkedHashMap<>();
        try (java.nio.file.DirectoryStream<Path> sources = Files.newDirectoryStream(repo.resolve(
                "core/src/test/java/top/weixiansen574/hybridfilexfer/core/stage0"), "Stage0Timeline*.java")) {
            for (Path source : sources) sourceHashes.put(repo.relativize(source).toString().replace('\\', '/'),
                    sha(Files.readAllBytes(source)));
        }
        result.put("timeline_fixture_sha256", sourceHashes);
        result.putAll(map("jvm_version", System.getProperty("java.runtime.version"), "os_name", System.getProperty("os.name"),
                "os_arch", System.getProperty("os.arch"), "cpu_count", Runtime.getRuntime().availableProcessors(),
                "disk_type", "unidentified; filesystem " + Files.getFileStore(repo).type(),
                "clock", "System.nanoTime; absolute endpoints share one JVM clock", "mode", FULL ? "full" : "smoke",
                "warmup_runs", FULL ? 3 : 0, "sample_count_per_scenario", FULL ? 10 : 1,
                "terminal_observation_ms", TERMINAL_MS, "quiescence_observation_ms", QUIET_MS,
                "sampler_poll_ns", 500000, "quiescence_confirmation_ms", 20,
                "thread_scope", "scenario ThreadGroup; stage0-rail-* proxy infrastructure counted separately",
                "measurement_overhead", "thread enumeration, callbacks and Java resource probes included",
                "deadlock_detection_scope", "JVM ThreadMXBean, independent of quiescence timing"));
        return result;
    }
    static Map<String, Object> summarize(List<Map<String, Object>> samples, String field) {
        List<Double> values = new ArrayList<>();
        for (Map<String, Object> sample : samples) {
            Object value = sample.get(field); if (value instanceof Number) values.add(((Number) value).doubleValue());
        }
        Map<String, Object> result = map("unit", "ms", "sample_count", samples.size(), "observed_count", values.size(),
                "missing_count", samples.size() - values.size(), "raw_observed_values", values);
        if (values.isEmpty()) result.putAll(map("p50", null, "p95", null, "p99", null, "min", null, "max", null, "cv", null));
        else result.putAll(Stage0BenchmarkSupport.stats(values, "ms"));
        result.put("sample_count", samples.size()); return result;
    }
}
