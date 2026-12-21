package top.weixiansen574.hybridfilexfer.jdkcore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.Locale;
import top.weixiansen574.hybridfilexfer.core.OpenFileHandle;
import top.weixiansen574.hybridfilexfer.core.ReceiveFile;

/** New destinations are staged; existing destinations retain the legacy in-place write semantics. */
public final class OwnedReceiveFile implements ReceiveFile {
    private static final Object LOCK = new Object();
    private final Path target;
    private final Path directory;
    private final Path data;
    private final Path owner;
    private final Path guard;
    private final boolean existing;
    private final FileTime directoryCreated;
    private boolean published;
    private boolean finished;

    public OwnedReceiveFile(String path, long size) throws IOException {
        if(size<0)throw new IOException("Invalid receive size");
        target=java.nio.file.Paths.get(path).toAbsolutePath().normalize();
        synchronized (LOCK) {
            existing=Files.exists(target,LinkOption.NOFOLLOW_LINKS);
            if(existing && !Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Receive destination is not a regular file");
            directory=Files.createTempDirectory(target.getParent(),".hfx-receive-");
            directoryCreated=Files.readAttributes(directory,java.nio.file.attribute.BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS).creationTime();
            data=directory.resolve("data"); owner=directory.resolve("owner"); guard=directory.resolve("guard");
            // Hard-link identity works on Windows even though BasicFileAttributes.fileKey is null.
            // Unsupported filesystems fail before any existing target is modified.
            if(existing) Files.createLink(data,target); else Files.createFile(data);
            Files.createLink(owner,data);
            Files.createLink(guard,data);
            verify();
            if(existing && !Files.isSameFile(target,data)) throw new IOException("Receive target changed");
            try(FileChannel channel=FileChannel.open(data,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                channel.truncate(size);
                if(channel.size()<size && size>0) {
                    channel.position(size-1); channel.write(ByteBuffer.wrap(new byte[1]));
                }
            }
        }
    }

    private void verifyOwner() throws IOException {
        if(finished || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)
                || !directoryCreated.equals(Files.readAttributes(directory,java.nio.file.attribute.BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS).creationTime())
                || !Files.isRegularFile(owner,LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(guard,LinkOption.NOFOLLOW_LINKS) || !Files.isSameFile(owner,guard))
            throw new IOException("Receive ownership changed; cleanup refused");
    }

    private void verify() throws IOException {
        verifyOwner();
        if(!Files.isRegularFile(data,LinkOption.NOFOLLOW_LINKS) || !Files.isSameFile(data,owner))
            throw new IOException("Receive staging binding changed; cleanup refused");
    }

    @Override public OpenFileHandle open() throws IOException {
        synchronized(LOCK) {
            verify();
            FileChannel channel=FileChannel.open(data,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            try { verify(); } catch(IOException failure) {channel.close();throw failure;}
            return new OpenFileHandle() {
                @Override public FileChannel getChannel(){return channel;}
                @Override public void close() throws IOException {channel.close();}
            };
        }
    }

    private void publish() throws IOException {
        verify();
        if(existing) {
            if(!Files.isSameFile(target,data))throw new IOException("Receive target binding changed");
        } else {
            if(System.getProperty("os.name","").toLowerCase(Locale.ROOT).contains("win")) {
                Files.move(data,target); // Windows no-replace MoveFileEx; an intervening target wins.
            } else {
                Files.createLink(target,data); // Atomic no-clobber publication on Unix.
                Files.delete(data);
            }
        }
        published=true;
    }

    @Override public void complete(long modified) throws IOException {
        synchronized(LOCK) {
            verify();
            Files.setLastModifiedTime(data,FileTime.fromMillis(modified));
            publish();
            cleanup();
        }
    }

    private void cleanup() throws IOException {
        verifyOwner();
        if(existing || !published) {verify();Files.delete(data);}
        Files.delete(owner); Files.delete(guard);
        // Windows scanners can briefly retain a deleted child handle. Retry only removal
        // of this still-empty owned directory; never recurse or touch an unverified entry.
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(200);
        while(true) {
            try {Files.delete(directory);break;}
            catch(java.nio.file.FileSystemException busy) {
                if(System.nanoTime()>=deadline || !Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)
                        || !directoryCreated.equals(Files.readAttributes(directory,java.nio.file.attribute.BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS).creationTime()))throw busy;
                try {Thread.sleep(5);}
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("Receive cleanup interrupted",interrupted);}
            }
        }
        finished=true;
    }

    @Override public void abort(boolean explicit) throws IOException {
        synchronized(LOCK) {
            if(finished)return;
            if(!existing && !explicit && !published)publish(); // Keep legacy disconnect/resume data.
            cleanup(); // Never deletes the final path, including an independently rebound target.
        }
    }
}
