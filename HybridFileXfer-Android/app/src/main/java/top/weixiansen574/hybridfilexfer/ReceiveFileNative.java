package top.weixiansen574.hybridfilexfer;

final class ReceiveFileNative {
    static {System.loadLibrary("native-memory");}
    private ReceiveFileNative(){ }
    static native int setModified(int descriptor,long modified);
    static native int finish(boolean publish,int directoryDescriptor,byte[] target,
                             long directoryDevice,long directoryInode,long device,long inode);
}
