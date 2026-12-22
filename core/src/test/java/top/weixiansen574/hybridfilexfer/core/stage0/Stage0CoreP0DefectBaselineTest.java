package top.weixiansen574.hybridfilexfer.core.stage0;

import com.google.gson.JsonPrimitive;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ByteChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import top.weixiansen574.hybridfilexfer.core.AbstractHFXServer;
import top.weixiansen574.hybridfilexfer.core.FileBlock;
import top.weixiansen574.hybridfilexfer.core.HFXClient;
import top.weixiansen574.hybridfilexfer.core.HFXService;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.ReceiveFileCall;
import top.weixiansen574.hybridfilexfer.core.TransferConnection;
import top.weixiansen574.hybridfilexfer.core.TransferIdentifiers;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ConnectServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcCapabilities;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcFrameLimits;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2ContractEngine;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.nio.DataByteChannel;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** Unchanged defect characterizations coexist with unconditional regressions for repaired ownership. */
public class Stage0CoreP0DefectBaselineTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static void baseline(String contract, boolean defect) {
        assertEquals(contract, !Boolean.getBoolean("hfx.stage0.assertFixed"), defect);
    }

    private LocalWriter writer(LinkedBlockingDeque<ByteBuffer> buffers) {
        return new LocalWriter(buffers);
    }

    /** Only the disk operations and counters used by these characterizations. */
    private static final class LocalWriter extends WriteFileCall {
        final Counts telemetry = new Counts();
        LocalWriter(LinkedBlockingDeque<ByteBuffer> buffers) { super(buffers, 1); }
        @Override protected void createParentDirIfNotExists(String path) throws IOException {
            File parent = new File(path).getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
        }
        @Override protected void tryMkdirs(String path) throws IOException {
            Files.createDirectories(new File(path).toPath());
        }
        @Override protected top.weixiansen574.hybridfilexfer.core.OpenFileHandle openWritableFile(
                String path, long size, boolean preallocate) throws IOException {
            java.io.RandomAccessFile file = new java.io.RandomAccessFile(path, "rw");
            try {
                if (preallocate) { file.setLength(size); telemetry.lengths++; }
                return new top.weixiansen574.hybridfilexfer.core.OpenFileHandle() {
                    public FileChannel getChannel() { return file.getChannel(); }
                    public void close() throws IOException { file.close(); }
                };
            } catch (IOException | RuntimeException error) { file.close(); throw error; }
        }
        @Override protected boolean setFileLastModified(String path, long time) {
            telemetry.stamps++;
            return new File(path).setLastModified(time);
        }
    }

    private static final class Counts {
        long lengths, stamps;
        long count(String operation) {
            if ("setLength".equals(operation)) return lengths;
            if ("setLastModified".equals(operation)) return stamps;
            throw new AssertionError("unexpected counter: " + operation);
        }
    }

    private static FileBlock block(File file, int fileIndex, long totalSize, int index, int value) {
        ByteBuffer buffer = ByteBuffer.allocate(4);
        while (buffer.hasRemaining()) buffer.put((byte) value);
        return new FileBlock(true, fileIndex, file.getPath(), 10000L + value, totalSize, index, 4, buffer);
    }

    @Test public void p001DuplicateBlockZeroFalselyCompletes() throws Exception {
        File file = temporary.newFile();
        LocalWriter call = writer(new LinkedBlockingDeque<ByteBuffer>());
        try {
            call.putBlock(block(file, 0, 8, 0, 1), 0);
            call.putBlock(block(file, 0, 8, 0, 2), 0);
            call.finishChannel(0);
            call.call();
            byte[] actual = Files.readAllBytes(file.toPath());
            baseline("P0-01 duplicate blocks must be rejected, never complete a missing range",
                    Arrays.equals(new byte[] {2, 2, 2, 2, 0, 0, 0, 0}, actual)
                            && call.telemetry.count("setLastModified") == 1);
        } finally { call.cancel(); }
    }

    @Test public void p001MissingBlockEofFalselyCompletes() throws Exception {
        File file = temporary.newFile();
        LocalWriter call = writer(new LinkedBlockingDeque<ByteBuffer>());
        try {
            call.putBlock(block(file, 0, 8, 0, 1), 0);
            call.finishChannel(0);
            call.call();
            baseline("P0-01 EOF must reject incomplete file coverage",
                    Files.readAllBytes(file.toPath())[7] == 0 && call.telemetry.count("setLastModified") == 1);
        } finally { call.cancel(); }
    }

    @Test public void p001FileIndexMetadataSwapWritesOriginalPath() throws Exception {
        File first = temporary.newFile();
        File swapped = new File(temporary.getRoot(), "swapped");
        LocalWriter call = writer(new LinkedBlockingDeque<ByteBuffer>());
        try {
            call.putBlock(block(first, 7, 8, 0, 1), 0);
            call.putBlock(block(swapped, 7, 8, 1, 2), 0);
            call.finishChannel(0);
            call.call();
            baseline("P0-01 a live fileIndex must bind immutable metadata",
                    !swapped.exists() && Files.readAllBytes(first.toPath())[7] == 2);
        } finally { call.cancel(); }
    }

    @Test public void p001CompletedFileIndexReuseTruncatesOriginal() throws Exception {
        File file = temporary.newFile();
        LocalWriter call = writer(new LinkedBlockingDeque<ByteBuffer>());
        try {
            call.putBlock(block(file, 7, 4, 0, 1), 0);
            call.putBlock(block(file, 7, 4, 0, 2), 0);
            call.finishChannel(0);
            call.call();
            baseline("P0-01 completed identities must reject replay",
                    call.telemetry.count("setLength") == 2 && Files.readAllBytes(file.toPath())[0] == 2);
        } finally { call.cancel(); }
    }

    private static ReadFileCall reader(List<RemoteFile> files) {
        Directory dir = new Directory("/", Directory.FILE_SYSTEM_UNIX);
        return new ReadFileCall(new LinkedBlockingDeque<ByteBuffer>(), files, dir, dir, 1, 4) {
            @Override protected boolean fileExists(String path) { return !path.contains("vanished"); }
            @Override protected List<RemoteFile> listFiles(String path) { return Collections.emptyList(); }
            @Override protected FileChannel openFile(String path) { throw new AssertionError("unexpected file open"); }
            @Override protected void closeFile() { }
        };
    }

    @Test public void p001VanishedSourceIsSilentlySkipped() throws Exception {
        ReadFileCall call = reader(Collections.singletonList(new RemoteFile("vanished", "/vanished", 1, 4, false)));
        try {
            call.call();
            baseline("P0-01 vanished requested sources must report failure", call.takeBlock() == ReadFileCall.END_POINT);
        } finally { call.cancelByUser(); }
    }

    @SuppressWarnings("unchecked")
    private static <T> T noop(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> null);
    }

    private static final class Bytes implements ByteChannel {
        private final ByteBuffer bytes;
        private boolean open = true;
        Bytes(byte[] bytes) { this.bytes = ByteBuffer.wrap(bytes); }
        @Override public int read(ByteBuffer target) {
            if (!bytes.hasRemaining()) return -1;
            int count = Math.min(target.remaining(), bytes.remaining());
            for (int i = 0; i < count; i++) target.put(bytes.get());
            return count;
        }
        @Override public int write(ByteBuffer source) { throw new AssertionError("unexpected write"); }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { open = false; }
    }

    @Test public void p002NegativeLengthStrandsWriterAndBuffer() throws Exception {
        LinkedBlockingDeque<ByteBuffer> buffers = new LinkedBlockingDeque<>();
        buffers.add(ByteBuffer.allocate(4));
        LocalWriter call = writer(buffers);
        FutureTask<Void> task = new FutureTask<>(call);
        Thread thread = worker(task, "negative-length-writer");
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeShort(TransferIdentifiers.FILE);
            out.writeInt(0); out.writeUTF("ignored"); out.writeLong(0); out.writeLong(4); out.writeInt(0); out.writeInt(-1);
            out.flush();
            boolean negativeLimit = false;
            try (Bytes input = new Bytes(bytes.toByteArray())) {
                ReceiveFileCall receive = new ReceiveFileCall(0, new TransferConnection("loopback", new DataByteChannel(input)),
                        call, noop(TransferFileCallback.class), 4);
                try { receive.call(); } catch (IllegalArgumentException expected) { negativeLimit = true; }
            }
            await(() -> thread.getState() == Thread.State.WAITING, 500);
            baseline("P0-02 malformed lengths must cancel/finish writer and recycle held buffer",
                    negativeLimit && !task.isDone() && !call.isCanceled() && buffers.isEmpty());
        } finally { call.cancel(); join(thread); }
    }

    private static Object field(Object object, Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name); field.setAccessible(true); return field.get(object);
    }
    private static void set(Object object, Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name); field.setAccessible(true); field.set(object, value);
    }

    private static final class Service extends HFXService {
        Service() { super(new top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider()); }
        private int ordinal;
        void prepare() { plannedLocalBufferCount = 4; connections = Collections.singletonList((TransferConnection) null); }
        void allocate() throws IOException { ensureTransferBuffersAllocated(); }
        void clear() { buffers.clear(); }
        void control(DataByteChannel channel) { ctChannel = channel; }
        @Override protected ByteBuffer allocateLazyBuffer(int size) {
            if (ordinal++ == 2) throw new OutOfMemoryError("stage0 injected allocation ordinal 2");
            return ByteBuffer.allocateDirect(16);
        }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int rails) {
            throw new AssertionError("unexpected writer");
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                List<RemoteFile> files, Directory local, Directory remote, int threads) {
            throw new AssertionError("unexpected reader");
        }
    }

    @Test public void p003PartialOomRetainsEarlierAllocations() throws Exception {
        Service service = new Service();
        service.prepare();
        try {
            boolean oom = false;
            try { service.allocate(); } catch (OutOfMemoryError expected) { oom = true; }
            assertTrue("injected allocation site reached", oom);
            baseline("P0-03 partial OOM must release ordinals 0..k-1", service.getAllocatedBufferCount() == 2);
        } finally { service.clear(); }
    }

    @Test public void p202DirectoryQueueGrowsWithoutBufferBackpressure() throws Exception {
        List<RemoteFile> directories = new ArrayList<>();
        for (int i = 0; i < 2048; i++) directories.add(new RemoteFile("d" + i, "/d" + i, 0, 0, true));
        ReadFileCall call = reader(directories);
        try {
            call.call();
            Object queue = field(call, ReadFileCall.class, "deque");
            baseline("P2-02 directory records must obey a bounded admission budget",
                    ((LinkedBlockingDeque<?>) queue).size() == 2049
                            && ((LinkedBlockingDeque<?>) queue).remainingCapacity() > 1000000);
        } finally { call.cancelByUser(); }
    }

    private static IpcV2ContractEngine engine(IpcV2ContractEngine.EventEmitter emitter) {
        return new IpcV2ContractEngine("pc", "stage0", Collections.singletonList(IpcCapabilities.DIAG_EVENTS_V1), emitter);
    }

    @Test public void p004SlowDiagnosticConsumerBlocksProducer() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        IpcV2ContractEngine engine = engine((event, payload) -> {
            entered.countDown();
            try { release.await(); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        });
        FutureTask<Void> task = new FutureTask<>(() -> {
            engine.recordDiagnosticEvent("WARN", "test", "test", "test", null, null, null); return null;
        });
        Thread thread = worker(task, "slow-diagnostic");
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            baseline("P0-04 slow consumers must not block recordDiagnosticEvent", !task.isDone());
        } finally { release.countDown(); join(thread); }
        task.get(1, TimeUnit.SECONDS);
    }

    @Test public void p006UserCancelDoesNotStartSilentPeerAbortDeadline() throws Exception {
        Service service = new Service();
        try (ServerSocketChannel listener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (SocketChannel client = SocketChannel.open(listener.getLocalAddress()); SocketChannel peer = listener.accept()) {
                service.control(new DataByteChannel(client));
                LocalWriter write = writer(new LinkedBlockingDeque<ByteBuffer>());
                set(service, HFXService.class, "activeWriteFileCall", write);
                Method method = HFXService.class.getDeclaredMethod("readControlBooleanWithAbortAwareness", AtomicBoolean.class, long.class);
                method.setAccessible(true);
                FutureTask<Object> task = new FutureTask<>(() -> method.invoke(service, new AtomicBoolean(false), 200L));
                Thread thread = worker(task, "silent-peer");
                try {
                    await(() -> {
                        try { return field(service, HFXService.class, "activeTransferControlSelector") != null; }
                        catch (Exception error) { throw new AssertionError(error); }
                    }, 1000);
                    assertTrue(service.cancelActiveTransfer());
                    Thread.sleep(450);
                    baseline("P0-06 user cancellation must bound the silent-peer acknowledgement wait", !task.isDone());
                } finally { client.close(); join(thread); write.cancel(); }
            }
        }
    }

    private static final class Server extends AbstractHFXServer {
        Server() { super(new top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider()); }
        @Override protected ByteBuffer createBuffer(int size) { return ByteBuffer.allocate(16); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int count) {
            throw new AssertionError("unexpected writer");
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                List<RemoteFile> files, Directory local, Directory remote, int count) {
            throw new AssertionError("unexpected reader");
        }
    }

    private static final class Client extends HFXClient {
        Client(int port) { super("127.0.0.1", port, "/", new top.weixiansen574.hybridfilexfer.core.transport.NioTransportProvider()); }
        @Override public ByteBuffer createBuffer(int size) { throw new AssertionError("lazy handshake must not allocate"); }
        @Override public long getAvailableMemoryMB() { return 64; }
        @Override protected boolean deleteLocalFile(String path) { return false; }
        @Override protected boolean mkdir(String parent, String child) { return false; }
        @Override protected List<RemoteFile> listFiles(String path) { return Collections.emptyList(); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int count) {
            throw new AssertionError("unexpected writer");
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                List<RemoteFile> files, Directory local, Directory remote, int count) {
            throw new AssertionError("unexpected reader");
        }
    }

    private static Thread startServer(Server server, int remoteCount) {
        return worker(new FutureTask<Void>(() -> {
            server.startServer(0, Collections.singletonList(new ServerNetInterface("loopback", InetAddress.getByName("127.0.0.1"), null)),
                    16, remoteCount, noop(ServerHandshakeCallback.class));
            return null;
        }), "handshake");
    }

    @Test public void p003PeerBufferCountHasNoUpperBound() throws Exception {
        Server server = new Server();
        Thread thread = startServer(server, Integer.MAX_VALUE);
        Client client = null;
        try {
            await(() -> server.getBoundPort() > 0, 1000);
            client = new Client(server.getBoundPort());
            client.setClientCapabilities(ProtocolConstants.ALL_V4_5_CAPS);
            assertTrue(client.connect(noop(ConnectServerCallback.class)));
            baseline("P0-03 reject an unbounded peer bufferCount at handshake admission",
                    ((Integer) field(client, HFXService.class, "plannedLocalBufferCount")) == Integer.MAX_VALUE);
        } finally { if (client != null) client.requestShutdown(); server.close(); join(thread); }
    }

    @Test public void p006CloseOwnsStalledInitialHandshake() throws Exception {
        Server server = new Server();
        Thread thread = startServer(server, 16);
        SocketChannel client = null;
        try {
            await(() -> server.getBoundPort() > 0, 1000);
            client = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.getBoundPort()));
            await(() -> {
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getClassName().endsWith("DataByteChannel") && frame.getMethodName().equals("readFully")) return true;
                }
                return false;
            }, 1000);
            long end = System.nanoTime() + HandshakeTestSupport.BUDGET;
            server.close();
            HandshakeTestSupport.join(thread, end);
            assertFalse(server.isControlSessionAlive());
            assertEquals(0, server.getAllocatedBufferCount());
            assertEquals(-1, server.getBoundPort());
            HandshakeTestSupport.peerClosed(client.socket(), end);
        } finally { if (client != null) client.close(); server.close(); join(thread); }
    }

    @Test public void p008QuotedJsonSecretMissesSanitizer() {
        String marker = "stage0-synthetic-marker";
        baseline("P0-08 sanitize quoted JSON keys", IpcV2ContractEngine.sanitizeString("{\"ipcToken\":\"" + marker + "\"}").contains(marker));
    }

    @Test public void p008PairSchemeMissesSanitizer() {
        String marker = "stage0-synthetic-marker";
        baseline("P0-08 sanitize the actual pairing scheme", IpcV2ContractEngine.sanitizeString("hfx-pair://" + marker).contains(marker));
    }

    @Test public void p008DiagnosticDtoAliasesRetainedState() throws Exception {
        IpcV2ContractEngine engine = engine(null);
        IpcV2Dtos.DiagnosticEvent event = engine.recordDiagnosticEvent("INFO", "test", "ORIGINAL", "clean", null, null, null);
        event.code = "MUTATED";
        IpcV2Dtos.DiagnosticEventsPage first = engine.getDiagnosticEvents(null);
        first.events.get(0).message = "changed through page";
        IpcV2Dtos.DiagnosticEventsPage second = engine.getDiagnosticEvents(null);
        baseline("P0-08 returned DTOs must be defensive snapshots",
                "MUTATED".equals(second.events.get(0).code) && "changed through page".equals(second.events.get(0).message));
    }

    @Test public void p008FortyFiveBackslashesOverflowOuterGsonFrame() throws Exception {
        IpcV2ContractEngine engine = engine(null);
        char[] chars = new char[45]; Arrays.fill(chars, '\\');
        for (int i = 0; i < 300; i++) {
            engine.recordDiagnosticEvent("INFO", "test", new String(chars), new String(chars), null, null, null);
        }
        IpcV2Dtos.SanitizedExportParams query = new IpcV2Dtos.SanitizedExportParams(); query.limit = 500;
        IpcV2Dtos.SanitizedDiagnosticExport export = engine.exportSanitizedDiagnostics(query);
        String frame = IpcJson.toJson(JsonRpcResponse.success(new JsonPrimitive(1), IpcJson.toJsonTree(export)));
        assertTrue(IpcFrameLimits.utf8ByteLength(export.content) <= IpcFrameLimits.MAX_EXPORT_CONTENT_BYTES);
        baseline("P0-08 account for outer Gson escaping within 131072 bytes", IpcFrameLimits.exceedsMaxFrameBytes(frame));
    }

    @Test public void p008OversizedFirstItemStallsPaginationCursor() throws Exception {
        IpcV2ContractEngine engine = engine(null);
        char[] chars = new char[IpcFrameLimits.MAX_EXPORT_CONTENT_BYTES + 1]; Arrays.fill(chars, 'x');
        engine.recordDiagnosticEvent("INFO", new String(chars), "test", "small", null, null, null);
        IpcV2Dtos.SanitizedDiagnosticExport first = engine.exportSanitizedDiagnostics(null);
        IpcV2Dtos.SanitizedExportParams query = new IpcV2Dtos.SanitizedExportParams(); query.afterSequence = first.nextSequence;
        IpcV2Dtos.SanitizedDiagnosticExport next = engine.exportSanitizedDiagnostics(query);
        baseline("P0-08 an oversized first event must advance or return an explicit error",
                first.content.isEmpty() && Boolean.TRUE.equals(first.hasMore) && first.nextSequence == 0
                        && next.nextSequence == 0 && next.content.isEmpty());
    }

    private static Thread worker(Runnable task, String name) {
        Thread thread = new Thread(task, "stage0-" + name); thread.setDaemon(true); thread.start(); return thread;
    }
    private static void join(Thread thread) throws InterruptedException {
        thread.join(1200);
        if (thread.isAlive()) { thread.interrupt(); thread.join(500); }
        assertFalse("helper thread leaked: " + thread.getName(), thread.isAlive());
    }
    private static void await(BooleanSupplier condition, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1000000;
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
        assertTrue("fixture did not reach synchronization point", condition.getAsBoolean());
    }
}
