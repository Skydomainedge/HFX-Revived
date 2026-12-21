package top.weixiansen574.hybridfilexfer.droidcore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.Closeable;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FileOpenFailureTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void cleanupKeepsPrimaryAndEverySuppressedFailureInCloseOrder() {
        RuntimeException primary = new IllegalStateException("stream acquisition");
        IOException earlier = new IOException("earlier");
        IOException channel = new IOException("channel");
        IOException stream = new IOException("stream");
        IOException descriptor = new IOException("descriptor");
        primary.addSuppressed(earlier);
        List<String> order = new ArrayList<>();
        FileOpenFailure.closeResources(primary,
                failing(order, "channel", channel),
                failing(order, "stream", stream),
                failing(order, "descriptor", descriptor));
        assertEquals(Arrays.asList("channel", "stream", "descriptor"), order);
        assertArrayEquals(new Throwable[]{earlier, channel, stream, descriptor}, primary.getSuppressed());
    }

    @Test public void partiallyConstructedOpenSkipsMissingResources() {
        RuntimeException primary = new IllegalStateException("constructor");
        List<String> order = new ArrayList<>();
        FileOpenFailure.closeResources(primary, null, null, () -> order.add("descriptor"));
        assertEquals(Arrays.asList("descriptor"), order);
        assertEquals(0, primary.getSuppressed().length);
    }

    @Test public void cleanupErrorCannotSkipTheDescriptorOrReplaceTheOpenError() {
        LinkageError primary = new LinkageError("open");
        LinkageError cleanup = new LinkageError("stream close");
        List<String> order = new ArrayList<>();
        FileOpenFailure.closeResources(primary, () -> { throw cleanup; }, () -> order.add("descriptor"));
        assertEquals(Arrays.asList("descriptor"), order);
        assertArrayEquals(new Throwable[]{cleanup}, primary.getSuppressed());
    }

    @Test public void selfSuppressionCannotReplaceFailureOrStopCleanup() {
        RuntimeException primary = new IllegalStateException("same failure");
        IOException later = new IOException("descriptor close");
        FileOpenFailure.closeResources(primary, () -> { throw primary; }, () -> { throw later; });
        assertArrayEquals(new Throwable[]{later}, primary.getSuppressed());
    }

    @Test public void cleanupDoesNotConsumeCancellationInterrupt() {
        Thread.currentThread().interrupt();
        try {
            RuntimeException primary = new IllegalStateException("interrupted open");
            IOException cleanup = new IOException("close");
            FileOpenFailure.closeResources(primary, () -> { throw cleanup; });
            assertTrue(Thread.currentThread().isInterrupted());
            assertArrayEquals(new Throwable[]{cleanup}, primary.getSuppressed());
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void realFileResourcesAreClosedEvenWhenAnotherCloseFails() throws Exception {
        FileOutputStream stream = new FileOutputStream(temporary.newFile());
        FileChannel channel = stream.getChannel();
        RuntimeException primary = new IllegalStateException("owner construction");
        IOException cleanup = new IOException("descriptor close");
        try {
            FileOpenFailure.closeResources(primary, channel, stream, () -> { throw cleanup; });
            assertFalse(channel.isOpen());
            assertFalse(stream.getFD().valid());
            assertArrayEquals(new Throwable[]{cleanup}, primary.getSuppressed());
        } finally {
            stream.close();
        }
    }

    private static Closeable failing(List<String> order, String name, IOException failure) {
        return () -> { order.add(name); throw failure; };
    }
}
