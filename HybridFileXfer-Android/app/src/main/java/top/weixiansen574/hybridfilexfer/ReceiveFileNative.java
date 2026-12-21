package top.weixiansen574.hybridfilexfer;

final class ReceiveFileNative {
    static {System.loadLibrary("native-memory");}
    private ReceiveFileNative(){ }
    static native int finish(boolean publish,byte[] directory,byte[] target,
                             long directoryDevice,long directoryInode,long device,long inode);
}
