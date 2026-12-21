package top.weixiansen574.hybridfilexfer.pc.engine;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import top.weixiansen574.hybridfilexfer.core.FileBlock;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkWriteFileCall;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ReceiveCancelTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void cancellationRemovesOnlyIncompleteNewFilesIncludingLruEviction() throws Exception {
        Path dir = temp.newFolder().toPath();
        LinkedBlockingDeque<ByteBuffer> pool = new LinkedBlockingDeque<>();
        JdkWriteFileCall writer = new JdkWriteFileCall(pool, 1, 1);
        FutureTask<Void> work = new FutureTask<>(writer);
        Thread thread = new Thread(work, "receive-cancel-test");
        thread.setDaemon(true);
        thread.start();
        try {
            block(writer, pool, dir.resolve("first"), 0, 0, 8);
            block(writer, pool, dir.resolve("second"), 1, 0, 8);
            writer.cancelWithError("Transfer cancelled");
            try { work.get(3, TimeUnit.SECONDS); throw new AssertionError("cancel reported success"); }
            catch (java.util.concurrent.ExecutionException expected) {
                assertTrue(expected.getCause().getMessage().contains("cancelled"));
            }
            assertFalse(Files.exists(dir.resolve("first")));
            assertFalse(Files.exists(dir.resolve("second")));
            try (java.util.stream.Stream<Path> children = Files.list(dir)) { assertTrue(children.count() == 0); }
        } finally { writer.cancel(); thread.join(3000); }
        assertFalse(thread.isAlive());
    }

    @Test public void cancellationPreservesExistingPrefixAndCompletedFiles() throws Exception {
        Path dir = temp.newFolder().toPath();
        Path old = dir.resolve("resume");
        byte[] original = new byte[]{9,8,7,6,5,4,3,2};
        Files.write(old, original);
        LinkedBlockingDeque<ByteBuffer> pool = new LinkedBlockingDeque<>();
        JdkWriteFileCall writer = new JdkWriteFileCall(pool, 1, 1);
        FutureTask<Void> work = new FutureTask<>(writer);
        Thread thread = new Thread(work, "receive-preserve-test");
        thread.setDaemon(true); thread.start();
        try {
            block(writer, pool, dir.resolve("complete"), 0, 0, 4);
            block(writer, pool, old, 1, 1, 8);
            writer.cancelWithError("Transfer cancelled");
            try { work.get(3, TimeUnit.SECONDS); throw new AssertionError("cancel reported success"); }
            catch (java.util.concurrent.ExecutionException expected) { assertNotNull(expected.getCause()); }
            // Existing targets retain the authorized in-place write/partial-resume semantics.
            assertArrayEquals(new byte[]{9,8,7,6,1,2,3,4}, Files.readAllBytes(old));
            assertArrayEquals(new byte[]{1,2,3,4}, Files.readAllBytes(dir.resolve("complete")));
        } finally { writer.cancel(); thread.join(3000); }
        assertFalse(thread.isAlive());
    }

    private static void block(JdkWriteFileCall writer, LinkedBlockingDeque<ByteBuffer> pool,
                              Path path, int file, int index, int total) throws Exception {
        ByteBuffer bytes = ByteBuffer.allocate(4); bytes.put(new byte[]{1,2,3,4});
        writer.putBlock(new FileBlock(true, file, path.toString(), 1730000000000L, total, index, 4, bytes), 0);
        assertNotNull("writer must recycle the exact block before cancellation", pool.poll(3, TimeUnit.SECONDS));
    }

    @Test public void confirmedPeerCancellationDiscardsNewDestination() throws Exception { peerInterruption(true); }
    @Test public void ambiguousPeerDisconnectKeepsPartialData() throws Exception { peerInterruption(false); }

    private void peerInterruption(boolean confirmed) throws Exception {
        Path target=temp.newFolder().toPath().resolve("peer");
        LinkedBlockingDeque<ByteBuffer> pool=new LinkedBlockingDeque<>();
        JdkWriteFileCall writer=new JdkWriteFileCall(pool,1,1);
        FutureTask<Void> work=new FutureTask<>(writer);
        Thread thread=new Thread(work,"receive-peer-test");thread.setDaemon(true);thread.start();
        try {
            block(writer,pool,target,0,0,8);
            writer.cancelByPeer();work.get(3,TimeUnit.SECONDS);
            assertFalse("no publication before the final control acknowledgement",Files.exists(target));
            writer.finishPeerInterruption(confirmed);writer.finishPeerInterruption(false);
            if(confirmed)assertFalse(Files.exists(target));
            else assertArrayEquals(new byte[]{1,2,3,4,0,0,0,0},Files.readAllBytes(target));
        }finally{writer.cancel();thread.join(3000);}
        assertFalse(thread.isAlive());
    }
}
