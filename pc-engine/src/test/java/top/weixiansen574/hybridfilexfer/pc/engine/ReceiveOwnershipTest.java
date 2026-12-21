package top.weixiansen574.hybridfilexfer.pc.engine;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import top.weixiansen574.hybridfilexfer.core.OpenFileHandle;
import top.weixiansen574.hybridfilexfer.jdkcore.OwnedReceiveFile;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ReceiveOwnershipTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static Path data(OwnedReceiveFile file) throws Exception {
        Field f=OwnedReceiveFile.class.getDeclaredField("data");f.setAccessible(true);return (Path)f.get(file);
    }
    private static void write(OwnedReceiveFile file,byte[] bytes) throws Exception {
        try(OpenFileHandle handle=file.open()) {
            ByteBuffer buffer=ByteBuffer.wrap(bytes);
            while(buffer.hasRemaining())handle.getChannel().write(buffer);
        }
    }
    @Test public void newDestinationConflictDoesNotReplaceIndependentFile() throws Exception {
        Path target=temp.newFolder().toPath().resolve("result");
        OwnedReceiveFile file=new OwnedReceiveFile(target.toString(),4);
        Files.write(target,new byte[]{9,8});
        try{file.complete(1730000000000L);fail("must reject conflict");}catch(IOException expected){ }
        file.abort(true);
        assertArrayEquals(new byte[]{9,8},Files.readAllBytes(target));
    }
    @Test public void reboundStagingFileIsNotDeleted() throws Exception {
        Path dir=temp.newFolder().toPath(),target=dir.resolve("result");
        OwnedReceiveFile file=new OwnedReceiveFile(target.toString(),4);
        Path stage=data(file);
        Files.move(stage,dir.resolve("owned"));Files.write(stage,new byte[]{7});
        try{file.complete(0);fail("must refuse rebound staging");}catch(IOException expected){ }
        try{file.abort(true);fail("must report cleanup refusal");}catch(IOException expected){ }
        assertArrayEquals(new byte[]{7},Files.readAllBytes(stage));
        assertFalse(Files.exists(target));assertTrue(Files.exists(dir.resolve("owned")));
    }
    @Test public void completedOverwriteAndDisconnectPartialAreRetained() throws Exception {
        Path dir=temp.newFolder().toPath(),target=dir.resolve("result");
        Files.write(target,new byte[]{9,8,7,6});
        OwnedReceiveFile existing=new OwnedReceiveFile(target.toString(),4);
        write(existing,new byte[]{1,2,3,4});existing.complete(1730000000000L);existing.abort(true);
        assertArrayEquals(new byte[]{1,2,3,4},Files.readAllBytes(target));
        Path partial=dir.resolve("partial");OwnedReceiveFile file=new OwnedReceiveFile(partial.toString(),8);
        write(file,new byte[]{5,6,7,8});file.abort(false);
        assertArrayEquals(new byte[]{5,6,7,8,0,0,0,0},Files.readAllBytes(partial));
    }
    @Test public void existingReboundTargetIsNotOverwrittenOrDeleted() throws Exception {
        Path dir=temp.newFolder().toPath(),target=dir.resolve("result");
        Files.write(target,new byte[]{9,8,7,6});
        OwnedReceiveFile file=new OwnedReceiveFile(target.toString(),4);
        Files.move(target,dir.resolve("old"));Files.write(target,new byte[]{7,7});
        write(file,new byte[]{1,2,3,4});
        try{file.complete(0);fail("must reject target rebind");}catch(IOException expected){ }
        file.abort(true);
        assertArrayEquals(new byte[]{7,7},Files.readAllBytes(target));
        assertArrayEquals(new byte[]{1,2,3,4},Files.readAllBytes(dir.resolve("old")));
    }
}
