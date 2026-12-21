package top.weixiansen574.hybridfilexfer;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Root/local IO service owns new staging files; existing targets keep their in-place semantics. */
final class OwnedReceiveFile {
    private final File target;
    private final File directory;
    private final File data;
    private final long device;
    private final long inode;
    private final long directoryDevice;
    private final long directoryInode;
    private final boolean existing;
    private boolean published;
    private boolean finished;

    OwnedReceiveFile(String path,long size) throws IOException {
        if(size<0)throw new IOException("Invalid receive size");
        target=new File(path).getAbsoluteFile();
        try {
            StructStat previous=null;
            try {previous=Os.lstat(target.getPath());}
            catch(ErrnoException missing){if(missing.errno!=OsConstants.ENOENT)throw missing;}
            existing=previous!=null;
            if(existing && !OsConstants.S_ISREG(previous.st_mode))throw new IOException("Invalid receive target");
            if(existing) {directory=null;data=target;}
            else {
                directory=Files.createTempDirectory(target.getParentFile().toPath(),".hfx-receive-").toFile();
                Os.chmod(directory.getPath(),0700);
                data=new File(directory,"data");
                if(!data.createNewFile())throw new IOException("Receive create conflict");
            }
            StructStat identity=existing?previous:Os.lstat(data.getPath());
            device=identity.st_dev;inode=identity.st_ino;
            StructStat dir=directory==null?null:Os.lstat(directory.getPath());
            directoryDevice=dir==null?0:dir.st_dev;directoryInode=dir==null?0:dir.st_ino;
            FileDescriptor fd=openOwned();
            try {Os.ftruncate(fd,size);} finally {Os.close(fd);}
        } catch(ErrnoException failure){throw new IOException("Receive ownership unavailable",failure);}
    }

    private FileDescriptor openOwned() throws IOException,ErrnoException {
        FileDescriptor fd=Os.open(data.getPath(),OsConstants.O_WRONLY|OsConstants.O_NOFOLLOW|OsConstants.O_CLOEXEC,0);
        StructStat stat=Os.fstat(fd);
        if(stat.st_dev!=device || stat.st_ino!=inode || !OsConstants.S_ISREG(stat.st_mode)) {
            Os.close(fd);throw new IOException("Receive binding changed");
        }
        return fd;
    }

    ParcelFileDescriptor open() throws IOException {
        if(finished)throw new IOException("Receive finished");
        try {
            FileDescriptor fd=openOwned();
            try {return ParcelFileDescriptor.dup(fd);}finally{Os.close(fd);}
        }catch(ErrnoException failure){throw new IOException("Receive open failed",failure);}
    }

    private void publish() throws IOException {
        if(existing)return;
        int error=ReceiveFileNative.finish(true,directory.getPath().getBytes(StandardCharsets.UTF_8),
                target.getPath().getBytes(StandardCharsets.UTF_8),directoryDevice,directoryInode,device,inode);
        if(error!=0)throw new IOException("Receive publication failed safely, errno="+error);
        published=true;
    }

    void complete(long modified) throws IOException {
        try {FileDescriptor fd=openOwned();Os.close(fd);}
        catch(ErrnoException failure){throw new IOException("Receive binding changed",failure);}
        if(!data.setLastModified(modified))throw new IOException("Receive timestamp failed");
        publish();
        if(directory!=null && !directory.delete())throw new IOException("Receive directory cleanup failed");
        finished=true;
    }

    void abort(boolean explicit) throws IOException {
        if(finished)return;
        if(!existing && !published) {
            if(!explicit)publish();
            else {
                int error=ReceiveFileNative.finish(false,directory.getPath().getBytes(StandardCharsets.UTF_8),
                        target.getPath().getBytes(StandardCharsets.UTF_8),directoryDevice,directoryInode,device,inode);
                if(error!=0)throw new IOException("Receive cleanup refused, errno="+error);
            }
        }
        if(directory!=null && !directory.delete())throw new IOException("Receive directory cleanup failed");
        finished=true;
    }
}
