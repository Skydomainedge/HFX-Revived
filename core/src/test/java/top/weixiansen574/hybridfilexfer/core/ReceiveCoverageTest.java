package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.LinkedBlockingDeque;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ReceiveCoverageTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    private static class Writer extends WriteFileCall {
        final LinkedBlockingDeque<ByteBuffer> pool;
        int opened, closed, completed, aborted;
        boolean failWrite;

        Writer(LinkedBlockingDeque<ByteBuffer> pool) {
            super(pool, 1);
            this.pool = pool;
        }

        @Override protected void createParentDirIfNotExists(String path) { }
        @Override protected void tryMkdirs(String path) { throw new AssertionError(); }
        @Override protected boolean setFileLastModified(String path, long time) { throw new AssertionError(); }
        @Override protected OpenFileHandle openWritableFile(String path, long size, boolean first) {
            throw new AssertionError();
        }
        @Override protected ReceiveFile beginReceiveFile(String path, long size) {
            return new ReceiveFile() {
                public OpenFileHandle open() throws IOException {
                    RandomAccessFile file = new RandomAccessFile(path, failWrite ? "r" : "rw");
                    if (!failWrite) file.setLength(size);
                    opened++;
                    return new OpenFileHandle() {
                        public FileChannel getChannel() { return file.getChannel(); }
                        public void close() throws IOException { file.close(); closed++; }
                    };
                }
                public void complete(long modified) { assertEquals(opened, closed); completed++; }
                public void abort(boolean explicit) { assertEquals(opened, closed); aborted++; }
            };
        }

        void runBlocks(FileBlock... blocks) throws Exception {
            for (FileBlock block : blocks) putBlock(block, 0);
            finishChannel(0);
            try { call(); }
            finally {
                assertEquals(blocks.length, pool.size());
                assertEquals(opened, closed);
            }
        }
    }

    private static FileBlock block(Path path, long size, int index, int width, int length) {
        ByteBuffer data = ByteBuffer.allocate(length);
        for (int i = 0; i < length; i++) data.put((byte) (width * index + i));
        return new FileBlock(true, 0, path.toString(), 10, size, index, width, data);
    }

    @Test public void exactCoverageInReverseOrder() throws Exception {
        for (int size : new int[]{0, 8, 9}) {
            Path path = folder.newFile().toPath();
            Writer writer = new Writer(new LinkedBlockingDeque<>());
            byte[] expected = new byte[size];
            for (int i = 0; i < size; i++) expected[i] = (byte) i;
            FileBlock[] blocks = new FileBlock[Math.max(1, (size + 3) / 4)];
            for (int i = 0; i < blocks.length; i++) {
                blocks[blocks.length - 1 - i] = block(path, size, i, 4, Math.min(4, size - i * 4));
            }
            writer.runBlocks(blocks);
            assertArrayEquals(expected, Files.readAllBytes(path));
            assertEquals(1, writer.completed);
            assertEquals(0, writer.aborted);
        }
    }

    @Test public void rejectsGapsOverlapsAndInvalidTails() throws Exception {
        Path path = folder.newFile().toPath();
        for (FileBlock invalid : new FileBlock[]{
                block(path, 8, 0, 4, 4), block(path, 8, 1, 2, 2),
                block(path, 8, 1, 4, 3), block(path, 8, 1, 4, 5),
                block(path, 8, -1, 4, 4), block(path, 8, 2, 4, 4),
                block(path, 9, 1, 4, 4)}) {
            Writer writer = new Writer(new LinkedBlockingDeque<>());
            assertThrows(IOException.class, () -> writer.runBlocks(block(path, 8, 0, 4, 4), invalid));
            assertEquals(0, writer.completed);
            assertEquals(1, writer.aborted);
        }
        Writer writer = new Writer(new LinkedBlockingDeque<>());
        assertThrows(IOException.class, () -> writer.runBlocks(block(path, 5, 0, 4, 4), block(path, 5, 1, 4, 0)));
        assertEquals(0, writer.completed);
        assertEquals(1, writer.aborted);
    }

    @Test public void failedWriteDrainsQueuedBuffersAndAbortsOnce() throws Exception {
        Path path = folder.newFile().toPath();
        Writer writer = new Writer(new LinkedBlockingDeque<>());
        writer.failWrite = true;
        assertThrows(java.nio.channels.NonWritableChannelException.class,
                () -> writer.runBlocks(block(path, 8, 0, 4, 4), block(path, 8, 1, 4, 4)));
        assertTrue(writer.isCanceled());
        assertEquals(0, writer.completed);
        assertEquals(1, writer.aborted);
    }
}
