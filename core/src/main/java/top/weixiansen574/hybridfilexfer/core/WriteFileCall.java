package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * Multi-rail disk writer with an LRU open-file handle pool and full-write loop.
 *
 * <p>Eliminates repeated {@code open / setLength / close} thrashing when heterogeneous
 * high-speed and low-speed rails deliver blocks from different files out of order:
 * each file is preallocated at most once ({@code preallocate=true}), kept in an LRU
 * handle pool (default capacity 12), written via {@code while (data.hasRemaining())},
 * and only closed + stamped with {@code setLastModified} once all blocks are written
 * with exact coverage. Incomplete files are aborted at EOF.</p>
 */
public abstract class WriteFileCall implements Callable<Void> {
    public static final int DEFAULT_MAX_OPEN_FILES = 12;

    private final LinkedBlockingDeque<ByteBuffer> buffers;
    private final boolean[] channelFinished;
    private final ArrayList<LinkedList<FileBlock>> dequeArray;
    private final int maxOpenFiles;
    private boolean canceled = false;
    private volatile String cancelErrorMessage = null;
    private volatile boolean explicitCancellation;
    private volatile boolean peerInterrupted;
    private boolean writerReturned;
    private boolean deferPeerCleanup = true;

    private final Set<Integer> completed = new HashSet<>();
    private final Set<String> destinations = new HashSet<>();
    private final Map<Integer, FileWriteState> activeFiles = new HashMap<>();
    private final LinkedHashMap<Integer, FileWriteState> openPool = new LinkedHashMap<>(16, 0.75f, true);
    private final List<DirEntry> createdDirs = new ArrayList<>();

    public WriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
        this(buffers, dequeCount, DEFAULT_MAX_OPEN_FILES);
    }

    public WriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount, int maxOpenFiles) {
        this.buffers = buffers;
        this.maxOpenFiles = Math.max(1, maxOpenFiles);
        this.dequeArray = new ArrayList<>(dequeCount);
        this.channelFinished = new boolean[dequeCount];
        for (int i = 0; i < dequeCount; i++) {
            dequeArray.add(new LinkedList<FileBlock>());
        }
    }

    private static final class FileWriteState {
        final int fileIndex;
        final String path;
        final long lastModified;
        final long totalSize;
        final long expectedBlocks;
        final int blockSize;
        // Sparse indices avoid allocating a bitmap sized by an untrusted high index.
        final Set<Integer> written = new HashSet<>();
        long cursor = -1;
        OpenFileHandle handle;
        ReceiveFile receiveFile;

        FileWriteState(FileBlock block) {
            fileIndex = block.fileIndex;
            path = block.path;
            lastModified = block.lastModified;
            totalSize = block.totalSize;
            blockSize = block.blockSize;
            expectedBlocks = block.calcBlockCount();
        }

        void validate(FileBlock block) throws IOException {
            // Fixed geometry gives each index exactly one legal, disjoint range.
            if (!path.equals(block.path) || lastModified != block.lastModified
                    || totalSize != block.totalSize || blockSize != block.blockSize
                    || totalSize < 0 || expectedBlocks > Integer.MAX_VALUE
                    || block.index < 0 || block.index >= expectedBlocks
                    || block.getLength() != Math.min(blockSize, totalSize - block.getStartPosition())
                    || written.contains(block.index)) {
                throw new IOException("Invalid or duplicate block " + block.index + " for file " + fileIndex);
            }
        }
    }

    private static final class DirEntry {
        final String path;
        final long lastModified;

        DirEntry(String path, long lastModified) {
            this.path = path;
            this.lastModified = lastModified;
        }
    }

    @Override
    public Void call() throws Exception {
        Exception pending = null;
        try {
            FileBlock block = takeBlock();
            while (block != null) {
                if (block.isDirectory()) {
                    if (block.data != null || block.totalSize != 0 || block.index != 0) {
                        recycleBuffer(block.data);
                        throw new IOException("Invalid directory record");
                    }
                    registerDestination(block);
                    completed.add(block.fileIndex);
                    tryMkdirs(block.path);
                    setFileLastModified(block.path, block.lastModified);
                    createdDirs.add(new DirEntry(block.path, block.lastModified));
                    block = takeBlock();
                    continue;
                }
                writeBlock(block);
                block = takeBlock();
            }

            if (cancelErrorMessage != null) {
                throw new IOException(cancelErrorMessage);
            }
            if (!isCanceled()) {
                finalizeAllRemaining();
            }
        } catch (Exception e) {
            pending = e;
            cancel();
            throw e;
        } finally {
            synchronized (this) {
                try {
                    closeAllOpenHandlesQuietly();
                    // Old peers also send INTERRUPT after a broken sibling rail. Only the
                    // existing final control acknowledgement confirms explicit user cancel.
                    if (!peerInterrupted || explicitCancellation || !deferPeerCleanup) {
                        try { releaseIncomplete(explicitCancellation); }
                        catch (Exception cleanup) {
                            if (pending != null) pending.addSuppressed(cleanup);
                            else throw cleanup;
                        }
                    }
                } finally {
                    completed.clear();
                    destinations.clear();
                    createdDirs.clear();
                    writerReturned = true;
                }
            }
        }
        return null;
    }

    private void registerDestination(FileBlock block) throws IOException {
        if (block.fileIndex < 0 || block.path == null || block.path.isEmpty()
                || completed.contains(block.fileIndex) || activeFiles.containsKey(block.fileIndex)
                || !destinations.add(block.path)) {
            throw new IOException("Invalid or reused destination for file " + block.fileIndex);
        }
    }

    private void writeBlock(FileBlock block) throws Exception {
        ByteBuffer data = block.data;
        try {
            FileWriteState state = activeFiles.get(block.fileIndex);
            if (state == null) {
                registerDestination(block);
                state = new FileWriteState(block);
                activeFiles.put(block.fileIndex, state);
            }
            state.validate(block);
            if (state.receiveFile == null) createParentDirIfNotExists(block.path);

            OpenFileHandle handle = acquireHandle(state);
            FileChannel channel = handle.getChannel();

            long startPos = block.getStartPosition();
            if (state.cursor != startPos) {
                channel.position(startPos);
                state.cursor = startPos;
            }

            data.flip();
            while (data.hasRemaining()) {
                int w = channel.write(data);
                if (w <= 0) {
                    throw new IOException("FileChannel.write returned " + w + " for " + state.path);
                }
                state.cursor += w;
            }

            state.written.add(block.index);
            if (state.written.size() == state.expectedBlocks) {
                closeHandleForState(state);
                state.receiveFile.complete(state.lastModified);
                activeFiles.remove(state.fileIndex);
                completed.add(state.fileIndex);
            }
        } finally {
            recycleBuffer(data);
        }
    }

    private OpenFileHandle acquireHandle(FileWriteState state) throws Exception {
        FileWriteState pooled = openPool.get(state.fileIndex);
        if (pooled != null && pooled.handle != null) {
            return pooled.handle;
        }

        while (openPool.size() >= maxOpenFiles) {
            Iterator<Map.Entry<Integer, FileWriteState>> it = openPool.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            FileWriteState evicted = it.next().getValue();
            it.remove();
            if (evicted.handle != null) {
                evicted.handle.close();
                evicted.handle = null;
                evicted.cursor = -1;
            }
        }

        if (state.receiveFile == null) state.receiveFile = beginReceiveFile(state.path, state.totalSize);
        OpenFileHandle handle = state.receiveFile.open();
        state.handle = handle;
        state.cursor = -1;
        openPool.put(state.fileIndex, state);
        return handle;
    }

    private void closeHandleForState(FileWriteState state) throws IOException {
        openPool.remove(state.fileIndex);
        if (state.handle != null) {
            try {
                state.handle.close();
            } finally {
                state.handle = null;
                state.cursor = -1;
            }
        }
    }

    private void finalizeAllRemaining() throws Exception {
        if (!activeFiles.isEmpty()) {
            throw new IOException("Incomplete block coverage at EOF for " + activeFiles.size() + " file(s)");
        }
        // Re-apply directory mtimes in reverse order since creating child files updates parent mtime
        for (int i = createdDirs.size() - 1; i >= 0; i--) {
            DirEntry dir = createdDirs.get(i);
            setFileLastModified(dir.path, dir.lastModified);
        }
        createdDirs.clear();
    }

    private void closeAllOpenHandlesQuietly() {
        for (FileWriteState state : openPool.values()) {
            if (state.handle != null) {
                try {
                    state.handle.close();
                } catch (IOException ignored) {
                }
                state.handle = null;
                state.cursor = -1;
            }
        }
        openPool.clear();
    }

    public ByteBuffer getBuffer() throws InterruptedException {
        return buffers.take();
    }

    public void recycleBuffer(ByteBuffer buffer) {
        if (buffer != null) {
            buffers.add(buffer);
        }
    }

    public synchronized void finishChannel(int tIndex) {
        channelFinished[tIndex] = true;
        notifyAll();
    }

    public synchronized void cancel() {
        canceled = true;
        for (LinkedList<FileBlock> deque : dequeArray) {
            while (!deque.isEmpty()) {
                FileBlock fb = deque.removeFirst();
                if (fb.data != null) {
                    buffers.add(fb.data);
                }
            }
        }
        notifyAll();
    }

    public synchronized void cancelWithError(String reason) {
        explicitCancellation = true;
        this.cancelErrorMessage = (reason != null && !reason.isEmpty()) ? reason : "Transfer cancelled";
        cancel();
    }

    /** Keeps the existing interrupted-frame/control acknowledgement sequence unchanged. */
    public synchronized void cancelByPeer() {
        peerInterrupted = true;
        cancel();
    }

    /** Called after the writer has returned; false preserves partials on ambiguous disconnects. */
    public synchronized void finishPeerInterruption(boolean confirmedUserCancellation) throws IOException {
        if (!peerInterrupted) return;
        if (!writerReturned) {
            deferPeerCleanup = false;
            if (confirmedUserCancellation) throw new IOException("Writer still active during cancellation acknowledgement");
            return;
        }
        try { releaseIncomplete(confirmedUserCancellation); }
        catch (Exception failure) { throw new IOException("Receive cleanup failed", failure); }
    }

    public boolean hadPeerInterruption() { return peerInterrupted; }

    private void releaseIncomplete(boolean explicit) throws Exception {
        Exception cleanup = null;
        for (FileWriteState state : activeFiles.values()) {
            if (state.receiveFile == null) continue;
            try { state.receiveFile.abort(explicit); state.receiveFile = null; }
            catch (Exception failure) {
                if (cleanup == null) cleanup = failure;
                else cleanup.addSuppressed(failure);
            }
        }
        if (cleanup != null) throw cleanup;
        activeFiles.clear();
    }

    public synchronized boolean isCanceled() {
        return canceled;
    }

    public synchronized void putBlock(FileBlock block, int tIndex) {
        if (canceled) {
            if (block.data != null) {
                buffers.add(block.data);
            }
            return;
        }
        dequeArray.get(tIndex).add(block);
        notifyAll();
    }

    private synchronized FileBlock takeBlock() throws InterruptedException {
        while (true) {
            if (canceled) {
                return null;
            }
            FileBlock block = tryTakeBlockInternal();
            if (block != null) {
                return block;
            }
            if (allChannelsFinished() && allQueuesEmpty()) {
                return null;
            }
            wait();
        }
    }

    public synchronized FileBlock tryTakeBlockInternal() {
        FileBlock minHead = null;
        int mdqIndex = -1;

        for (int i = 0; i < dequeArray.size(); i++) {
            LinkedList<FileBlock> deque = dequeArray.get(i);
            if (!deque.isEmpty()) {
                FileBlock head = deque.getFirst();
                if (minHead == null || head.compareTo(minHead) < 0) {
                    minHead = head;
                    mdqIndex = i;
                }
            }
        }
        if (minHead != null) {
            dequeArray.get(mdqIndex).removeFirst();
        }
        return minHead;
    }

    private boolean allChannelsFinished() {
        for (boolean finished : channelFinished) {
            if (!finished) return false;
        }
        return true;
    }

    private boolean allQueuesEmpty() {
        for (LinkedList<FileBlock> deque : dequeArray) {
            if (!deque.isEmpty()) return false;
        }
        return true;
    }

    protected abstract void createParentDirIfNotExists(String path) throws Exception;

    protected abstract void tryMkdirs(String path) throws Exception;

    protected abstract OpenFileHandle openWritableFile(String path, long totalSize, boolean preallocate) throws Exception;

    protected abstract boolean setFileLastModified(String path, long time) throws Exception;

    protected ReceiveFile beginReceiveFile(final String path, final long size) throws Exception {
        return new ReceiveFile() {
            private boolean first = true;
            @Override public OpenFileHandle open() throws Exception {
                OpenFileHandle handle = openWritableFile(path, size, first);
                first = false;
                return handle;
            }
            @Override public void complete(long modified) throws Exception { setFileLastModified(path, modified); }
            @Override public void abort(boolean explicit) { }
        };
    }
}
