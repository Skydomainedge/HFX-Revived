package top.weixiansen574.hybridfilexfer.droidcore;

import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;

import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;

public class DroidReadFileCall extends ReadFileCall {
    private final IIOService ioService;

    private ParcelFileDescriptor pfd;
    private FileInputStream fileInputStream;
    private FileChannel channel;

    public DroidReadFileCall(IIOService ioService, LinkedBlockingDeque<ByteBuffer> buffers,
                             List<RemoteFile> files, Directory localDir, Directory remoteDir,
                             int operateThreadCount) {
        super(buffers, files, localDir, remoteDir, operateThreadCount);
        this.ioService = ioService;
    }

    public DroidReadFileCall(IIOService ioService, LinkedBlockingDeque<ByteBuffer> buffers,
                             List<RemoteFile> files, Directory localDir, Directory remoteDir,
                             int operateThreadCount, int blockSize) {
        super(buffers, files, localDir, remoteDir, operateThreadCount, blockSize);
        this.ioService = ioService;
    }

    @Override
    protected boolean fileExists(String path) throws Exception {
        return ioService.fileExists(path);
    }

    @Override
    protected List<RemoteFile> listFiles(String path) throws Exception {
        return HFXServer.listLocalFiles(ioService, path);
    }

    @Override
    protected FileChannel openFile(String path) throws Exception {
        ParcelFileDescriptor descriptor = ioService.openReadableFile(path);
        if (descriptor == null) {
            throw new IOException("Failed to open readable file via IIOService: " + path);
        }
        FileInputStream stream = null;
        FileChannel openedChannel = null;
        try {
            stream = new FileInputStream(descriptor.getFileDescriptor());
            openedChannel = stream.getChannel();
            pfd = descriptor;
            fileInputStream = stream;
            channel = openedChannel;
            return openedChannel;
        } catch (RuntimeException | Error failure) {
            FileOpenFailure.closeResources(failure, openedChannel, stream, descriptor);
            throw failure;
        }
    }

    @Override
    protected void closeFile() throws Exception {
        try {
            if (channel != null) channel.close();
        } finally {
            try {
                if (fileInputStream != null) fileInputStream.close();
            } finally {
                if (pfd != null) pfd.close();
                channel = null;
                fileInputStream = null;
                pfd = null;
            }
        }
    }
}
