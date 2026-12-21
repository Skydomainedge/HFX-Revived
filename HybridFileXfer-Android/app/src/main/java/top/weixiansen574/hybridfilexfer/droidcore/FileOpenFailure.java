package top.weixiansen574.hybridfilexfer.droidcore;

import java.io.Closeable;

/** Releases resources that have not yet been handed to a successful file handle. */
final class FileOpenFailure {
    private FileOpenFailure() {
    }

    static void closeResources(Throwable failure, Closeable... resources) {
        for (Closeable resource : resources) {
            if (resource == null) continue;
            try {
                resource.close();
            } catch (Throwable cleanupFailure) {
                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            }
        }
    }
}
