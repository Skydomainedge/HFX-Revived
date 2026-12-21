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
    // These service-owned descriptors outlive every LRU data channel. Inodes cannot be
    // recycled while a lease can still compare their identities or perform cleanup.
    private ParcelFileDescriptor identityPin;
    private ParcelFileDescriptor directoryPin;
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
                data=new File(directory,"data");
            }
            if(directory!=null)directoryPin=pin(directory,OsConstants.O_RDONLY);
            StructStat dir=directoryPin==null?null:Os.fstat(directoryPin.getFileDescriptor());
            directoryDevice=dir==null?0:dir.st_dev;directoryInode=dir==null?0:dir.st_ino;
            checkDirectory();
            if(directoryPin!=null)Os.fchmod(directoryPin.getFileDescriptor(),0700);
            // Create and retain the FD in one operation; never close a newly created
            // file before pinning it (an unlinked inode could otherwise be recycled).
            identityPin=pin(data,OsConstants.O_WRONLY|(existing?0:OsConstants.O_CREAT|OsConstants.O_EXCL));
            StructStat identity=Os.fstat(identityPin.getFileDescriptor());
            device=identity.st_dev;inode=identity.st_ino;
            if(!OsConstants.S_ISREG(identity.st_mode) || (existing
                    && (device!=previous.st_dev || inode!=previous.st_ino)))
                throw new IOException("Receive binding changed during begin");
            FileDescriptor fd=openOwned();
            try {Os.ftruncate(identityPin.getFileDescriptor(),size);} finally {Os.close(fd);}
        } catch(ErrnoException failure){
            cleanupFailedConstruction(failure);throw new IOException("Receive ownership unavailable",failure);
        } catch(IOException | RuntimeException failure){cleanupFailedConstruction(failure);throw failure;}
    }

    private void cleanupFailedConstruction(Throwable failure) {
        try {if(identityPin!=null && directoryPin!=null)discard();}
        catch(IOException cleanup){failure.addSuppressed(cleanup);}
        finally {try{releasePins();}catch(IOException cleanup){failure.addSuppressed(cleanup);}}
    }

    private static ParcelFileDescriptor pin(File file,int mode) throws IOException,ErrnoException {
        FileDescriptor fd=Os.open(file.getPath(),mode|OsConstants.O_NOFOLLOW|OsConstants.O_CLOEXEC,0666);
        try{return ParcelFileDescriptor.dup(fd);}finally{Os.close(fd);}
    }

    private void releasePins() throws IOException {
        try {if(identityPin!=null)identityPin.close();}
        finally {identityPin=null;try{if(directoryPin!=null)directoryPin.close();}finally{directoryPin=null;}}
    }

    private void checkDirectory() throws IOException,ErrnoException {
        if(directory==null)return;
        StructStat stat=Os.lstat(directory.getPath());
        StructStat held=Os.fstat(directoryPin.getFileDescriptor());
        if(!OsConstants.S_ISDIR(stat.st_mode) || !OsConstants.S_ISDIR(held.st_mode)
                || stat.st_dev!=directoryDevice || stat.st_ino!=directoryInode
                || held.st_dev!=directoryDevice || held.st_ino!=directoryInode)
            throw new IOException("Receive directory binding changed");
    }

    private FileDescriptor openOwned() throws IOException,ErrnoException {
        checkDirectory();
        FileDescriptor fd=Os.open(data.getPath(),OsConstants.O_WRONLY|OsConstants.O_NOFOLLOW|OsConstants.O_CLOEXEC,0);
        try {
            StructStat stat=Os.fstat(fd);
            if(stat.st_dev!=device || stat.st_ino!=inode || !OsConstants.S_ISREG(stat.st_mode))
                throw new IOException("Receive binding changed");
            return fd;
        }catch(IOException | ErrnoException failure){Os.close(fd);throw failure;}
    }

    ParcelFileDescriptor open() throws IOException {
        if(finished)throw new IOException("Receive finished");
        try {
            FileDescriptor fd=openOwned();
            try {return ParcelFileDescriptor.dup(fd);}finally{Os.close(fd);}
        }catch(ErrnoException failure){throw new IOException("Receive open failed",failure);}
    }

    private void publish() throws IOException {
        if(existing) {
            try {FileDescriptor fd=openOwned();Os.close(fd);return;}
            catch(ErrnoException failure){throw new IOException("Receive binding changed",failure);}
        }
        try {checkDirectory();}
        catch(ErrnoException failure){throw new IOException("Receive directory binding changed",failure);}
        int error=ReceiveFileNative.finish(true,directoryPin.getFd(),
                target.getPath().getBytes(StandardCharsets.UTF_8),directoryDevice,directoryInode,device,inode);
        if(error!=0)throw new IOException("Receive publication failed safely, errno="+error);
        published=true;
    }

    void complete(long modified) throws IOException {
        complete(modified,null);
    }

    // Package-private deterministic interleaving seam; production passes no callback.
    void complete(long modified,Runnable beforeTimestamp) throws IOException {
        if(finished)throw new IOException("Receive finished");
        try {
            FileDescriptor fd=openOwned();Os.close(fd);
            if(beforeTimestamp!=null)beforeTimestamp.run();
            if(modified<0)throw new IOException("Invalid receive timestamp");
            int error=ReceiveFileNative.setModified(identityPin.getFd(),modified);
            if(error!=0)throw new IOException("Receive timestamp failed, errno="+error);
            // Covers a rebind after initial validation and before the FD metadata call.
            fd=openOwned();Os.close(fd);
            publish();
            removeDirectory();
        }catch(ErrnoException failure){throw new IOException("Receive binding changed",failure);}
        finally {
            // A failed commit remains a failed commit even if safe cleanup also fails.
            try {if(!existing && !published)discard();}
            finally {finished=true;releasePins();}
        }
    }

    void abort(boolean explicit) throws IOException {
        if(finished)return;
        try {
            if(!existing && !published) {
                if(!explicit)publish();
                else {discard();return;}
            }
            removeDirectory();
        }finally {finished=true;releasePins();}
    }

    private void discard() throws IOException {
        try {checkDirectory();}
        catch(ErrnoException failure){throw new IOException("Receive directory binding changed",failure);}
        int error=ReceiveFileNative.finish(false,directoryPin.getFd(),
                target.getPath().getBytes(StandardCharsets.UTF_8),directoryDevice,directoryInode,device,inode);
        if(error!=0)throw new IOException("Receive cleanup refused, errno="+error);
        removeDirectory();
    }

    private void removeDirectory() throws IOException {
        if(directory==null)return;
        try {checkDirectory();}
        catch(ErrnoException failure){throw new IOException("Receive directory binding changed",failure);}
        if(!directory.delete())throw new IOException("Receive directory cleanup failed");
    }
}
