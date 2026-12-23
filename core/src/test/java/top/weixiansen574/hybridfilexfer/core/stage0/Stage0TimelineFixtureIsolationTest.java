package top.weixiansen574.hybridfilexfer.core.stage0;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Injected streams exercise the real frozen-manifest validator without editing classpath resources. */
public class Stage0TimelineFixtureIsolationTest {
    private static final String MANIFEST = "/stage0-history/jvm_193359.json";
    private static final String SNAPSHOTS = "/stage0-history/core20-original-inputs/";
    private static final List<String> RESOURCES = List.of(MANIFEST,
            SNAPSHOTS + "Stage0AdmissionShutdownTest.java.txt",
            SNAPSHOTS + "Stage0CoreP0DefectBaselineTest.java.txt",
            SNAPSHOTS + "Stage0HandshakeLifecycleTest.java.txt",
            SNAPSHOTS + "Stage0MonitorRecording.java.txt",
            SNAPSHOTS + "Stage0PcControlBridge.java.txt");

    @Test public void baselineVerifiesOnlyBundledHistoricalResources() throws Exception {
        List<String> opened = new ArrayList<>();
        Map<String, Object> baseline = Stage0TimelineSupport.baseline(name -> {
            opened.add(name);
            return open(name);
        });
        assertEquals(RESOURCES, opened);
        assertEquals(28, baseline.get("historical_fixture_count"));
        assertEquals(5, baseline.get("historical_original_resource_count"));
        assertEquals(false, baseline.get("current_run_is_historical_baseline"));
        Map<?, ?> identities = (Map<?, ?>) baseline.get("fixture_identities");
        assertEquals(5, identities.size());
        for (Object value : identities.values()) {
            Map<?, ?> identity = (Map<?, ?>) value;
            assertEquals(identity.get("expected_sha256"), identity.get("historical_input_sha256"));
        }
        assertEquals(baseline, Stage0TimelineSupport.baseline());
    }

    @Test public void missingEachHistoricalResourceFails() {
        for (String resource : RESOURCES) {
            AssertionError failure = assertThrows(AssertionError.class, () -> Stage0TimelineSupport.baseline(
                    name -> name.equals(resource) ? null : open(name)));
            assertEquals("missing fixed historical input: " + resource, failure.getMessage());
        }
    }

    @Test public void singleByteChangeToEachHistoricalResourceFails() throws Exception {
        for (String resource : RESOURCES) {
            byte[] bytes = read(resource);
            int offset = resource.equals(MANIFEST) ? 1 : bytes.length - 1;
            assertEquals(resource, '\n', bytes[offset]);
            bytes[offset] = ' ';
            assertModifiedResourceFails(resource, bytes);
        }
    }

    @Test public void commentOnlyChangeToEachJavaSnapshotFails() throws Exception {
        byte[] comment = "\n// modified historical comment\n".getBytes(StandardCharsets.UTF_8);
        for (String resource : RESOURCES.subList(1, RESOURCES.size())) {
            byte[] original = read(resource);
            byte[] modified = Arrays.copyOf(original, original.length + comment.length);
            System.arraycopy(comment, 0, modified, original.length, comment.length);
            assertModifiedResourceFails(resource, modified);
        }
    }

    private static InputStream open(String resource) {
        return Stage0TimelineSupport.class.getResourceAsStream(resource);
    }

    private static byte[] read(String resource) throws Exception {
        try (InputStream input = open(resource)) {
            assertNotNull(resource, input);
            return input.readAllBytes();
        }
    }

    private static void assertModifiedResourceFails(String resource, byte[] modified) {
        AssertionError failure = assertThrows(AssertionError.class, () -> Stage0TimelineSupport.baseline(
                name -> name.equals(resource) ? new ByteArrayInputStream(modified) : open(name)));
        assertTrue(failure.getMessage(), failure.getMessage().startsWith("frozen fixture changed: " + resource));
    }
}
