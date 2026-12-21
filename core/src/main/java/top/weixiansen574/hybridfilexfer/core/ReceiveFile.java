package top.weixiansen574.hybridfilexfer.core;

/** Platform ownership of one receive destination, independent of LRU channel handles. */
public interface ReceiveFile {
    OpenFileHandle open() throws Exception;
    void complete(long modified) throws Exception;
    void abort(boolean explicitCancellation) throws Exception;
}
