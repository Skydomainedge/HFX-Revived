package top.weixiansen574.hybridfilexfer.core.stage0;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import org.junit.Assert;

/** Shared measurement utilities. Unsupported counters stay null, never estimated. */
public final class Stage0BenchmarkSupport {
    public static final boolean FULL = Boolean.getBoolean("hfx.stage0.fullBench");
    public static final Gson JSON = new GsonBuilder().serializeNulls().setPrettyPrinting().create();
    public static final long MIB = 1024L * 1024L;
    public static final File REPO = repo();
    private static final java.lang.invoke.MethodHandle ALLOCATOR = allocator();
    private Stage0BenchmarkSupport() { }

    private static File repo() {
        File dir = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (dir != null) {
            if (new File(dir, "core/build.gradle.kts").isFile()) return dir;
            if (new File(dir, "HybridFileXfer/core/build.gradle.kts").isFile()) return new File(dir, "HybridFileXfer");
            dir = dir.getParentFile();
        }
        throw new IllegalStateException("Cannot locate product checkout");
    }

    public static Map<String, Object> map(Object... fields) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        return result;
    }

    public static Map<String, Object> stats(List<Double> samples, String unit) {
        Assert.assertFalse("No measured samples for " + unit, samples.isEmpty());
        double[] values = new double[samples.size()];
        for (int i = 0; i < values.length; i++) values[i] = samples.get(i);
        Stage0Stats.Summary s = Stage0Stats.summarize(values);
        return map("unit", unit, "sample_count", values.length, "raw_samples", new ArrayList<>(samples),
                "p05", s.p05, "p50", s.p50, "p95", s.p95, "p99", s.p99,
                "min", s.min, "max", s.max, "cv", s.cv);
    }

    public static List<Double> samples(double value) {
        List<Double> result = new ArrayList<>(); result.add(value); return result;
    }

    public static String command(String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(REPO).redirectErrorStream(true).start();
        FutureTask<byte[]> drain = new FutureTask<>(() -> {
            try (InputStream in = process.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] bytes = new byte[4096]; int n;
                while ((n = in.read(bytes)) != -1) {
                    if (out.size() + n > 65536) throw new IllegalStateException("Command output exceeded bound");
                    out.write(bytes, 0, n);
                }
                return out.toByteArray();
            }
        });
        Thread thread = start(drain, "command");
        try {
            Assert.assertTrue("Command timed out", process.waitFor(15, TimeUnit.SECONDS));
            String output = new String(drain.get(2, TimeUnit.SECONDS), StandardCharsets.UTF_8).trim();
            Assert.assertEquals("Command failed: " + output, 0, process.exitValue());
            return output;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS); join(thread);
        }
    }

    public static void write(Map<String, Object> benchmarks) throws Exception {
        if (!FULL) return;
        Assert.assertEquals("Production baseline drift", "", command("git", "diff", "51e8850325426e3a3261547dce9d27cf4c012c42", "--",
                "core/src/main", "pc-engine/src/main", "pc-shell/src/main"));
        Map<String, Object> output = map("git_sha", command("git", "rev-parse", "HEAD"),
                "production_base", command("git", "rev-parse", "51e8850325426e3a3261547dce9d27cf4c012c42"),
                "production_diff_empty", true, "jvm_version", System.getProperty("java.runtime.version"),
                "os_arch", System.getProperty("os.arch"), "os_name", System.getProperty("os.name"),
                "cpu_count", Runtime.getRuntime().availableProcessors(),
                "disk_type", System.getProperty("hfx.stage0.diskType", "unidentified; local filesystem " + Files.getFileStore(REPO.toPath()).type()),
                "warmup_runs", benchmarks.keySet().stream().allMatch(k -> k.equals("B01") || k.equals("B02")) ? 3 : 0, "mode", "full", "benchmarks", benchmarks,
                "measurement_notes", "Java channel invocation counters are not kernel syscall traces. "
                        + "File I/O includes OS caches; instrumentation overhead is included.");
        File destination = new File(System.getProperty("hfx.stage0.out"));
        File parent = destination.getAbsoluteFile().getParentFile();
        if (parent != null) Files.createDirectories(parent.toPath());
        Files.write(destination.toPath(), (JSON.toJson(output) + "\n").getBytes(StandardCharsets.UTF_8));
        JsonObject parsed = JSON.fromJson(new String(Files.readAllBytes(destination.toPath()), StandardCharsets.UTF_8), JsonObject.class);
        Assert.assertEquals(benchmarks.size(), parsed.getAsJsonObject("benchmarks").size());
    }

    public static Thread start(Runnable work, String name) {
        Thread thread = new Thread(work, "stage0-bench-" + name);
        thread.setDaemon(true); thread.start(); return thread;
    }

    public static void join(Thread thread) throws InterruptedException {
        if (thread == null) return;
        thread.join(3000);
        if (thread.isAlive()) { thread.interrupt(); thread.join(400); }
        Assert.assertFalse("Worker leaked: " + thread.getName(), thread.isAlive());
    }

    @SuppressWarnings("unchecked")
    public static <T> T noop(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> null);
    }

    public static long directBytes() {
        long bytes = 0;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) bytes += pool.getMemoryUsed();
        }
        return bytes;
    }

    private static java.lang.invoke.MethodHandle allocator() {
        try {
            Class<?> api = Class.forName("com.sun.management.ThreadMXBean");
            Object bean = ManagementFactory.getThreadMXBean();
            if (!(Boolean) api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean)) {
                api.getMethod("setThreadAllocatedMemoryEnabled", boolean.class).invoke(bean, true);
            }
            return java.lang.invoke.MethodHandles.publicLookup().unreflect(api.getMethod("getThreadAllocatedBytes", long.class)).bindTo(bean);
        } catch (ReflectiveOperationException | RuntimeException unavailable) { return null; }
    }

    public static long allocated(long id) {
        if (ALLOCATOR == null) return -1;
        try { return (long) ALLOCATOR.invokeExact(id); }
        catch (Throwable unavailable) { return -1; }
    }

    public static double millis(long start) { return (System.nanoTime() - start) / 1000000.0; }

    /** GC notification durations are actual stop-the-world collector event durations. */
    public static final class GcPauses implements AutoCloseable {
        public final List<Double> pauses = Collections.synchronizedList(new ArrayList<Double>());
        private final List<NotificationEmitter> emitters = new ArrayList<>();
        private final NotificationListener listener = (notification, handback) -> {
            if ("com.sun.management.gc.notification".equals(notification.getType())) {
                CompositeData event = (CompositeData) notification.getUserData();
                CompositeData info = (CompositeData) event.get("gcInfo");
                pauses.add(((Number) info.get("duration")).doubleValue());
            }
        };
        public GcPauses() throws Exception {
            for (Object bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (bean instanceof NotificationEmitter) {
                    NotificationEmitter emitter = (NotificationEmitter) bean;
                    emitter.addNotificationListener(listener, null, null); emitters.add(emitter);
                }
            }
        }
        @Override public void close() throws Exception {
            for (NotificationEmitter emitter : emitters) emitter.removeNotificationListener(listener);
        }
    }

    /** Samples RSS using the OS, without confusing working set with Java heap or virtual memory. */
    public static final class Memory implements AutoCloseable {
        private final AtomicBoolean running = new AtomicBoolean(true);
        public final List<Map<String, Object>> curve = Collections.synchronizedList(new ArrayList<Map<String, Object>>());
        public volatile long peakDirect;
        public volatile long peakRss = -1;
        public volatile long currentRss = -1;
        private final long origin = System.nanoTime();
        private final Process rssProcess;
        private final Thread rssReader;
        private final Thread sampler;
        public Memory() throws Exception {
            if (File.separatorChar == '\\' && FULL) {
                String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
                rssProcess = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                        "$targetProcess = Get-Process -Id " + Long.parseLong(pid)
                        + "; while ($true) { $targetProcess.Refresh(); [Console]::WriteLine($targetProcess.WorkingSet64); Start-Sleep -Milliseconds 100 }")
                        .redirectError(new File("NUL")).start();
                rssReader = start(() -> {
                    try (java.io.BufferedReader reader = new java.io.BufferedReader(
                            new java.io.InputStreamReader(rssProcess.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            currentRss = Long.parseLong(line.trim()); peakRss = Math.max(peakRss, currentRss);
                        }
                    } catch (Exception error) { if (running.get()) throw new AssertionError(error); }
                }, "rss");
            } else { rssProcess = null; rssReader = null; }
            sampler = start(() -> {
                while (running.get()) {
                    sample();
                    try { Thread.sleep(100); } catch (InterruptedException stopped) { return; }
                }
            }, "memory");
        }
        public void sample() {
            long bytes = directBytes(); peakDirect = Math.max(peakDirect, bytes);
            curve.add(map("elapsed_ms", millis(origin), "direct_bytes", bytes, "rss_bytes", currentRss));
        }
        @Override public void close() throws Exception {
            running.set(false); sampler.interrupt(); join(sampler);
            if (rssProcess != null) { rssProcess.destroyForcibly(); rssProcess.waitFor(2, TimeUnit.SECONDS); join(rssReader); }
        }
    }
}
