package top.weixiansen574.hybridfilexfer.core.stage0;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Injected streams exercise the real frozen-manifest validator without editing classpath resources. */
public class Stage0TimelineFixtureIsolationTest {
    @Test public void allFrozenInputsUseFourExplicitHistoricalMappings() throws Exception {
        Map<String, Object> baseline = Stage0TimelineSupport.baseline();
        assertEquals(28, baseline.get("historical_fixture_count"));
        assertEquals(4, baseline.get("historical_original_resource_count"));
        assertEquals(4, Stage0TimelineSupport.HISTORICAL_RESOURCES.size());
        assertEquals(24, baseline.get("current_source_match_count"));
        assertEquals(4, baseline.get("current_source_mismatch_count"));
        assertEquals(false, baseline.get("current_run_is_historical_baseline"));
        Map<?, ?> identities = (Map<?, ?>) baseline.get("fixture_identities");
        assertEquals(28, identities.size());
        int resources = 0;
        for (Map.Entry<?, ?> entry : identities.entrySet()) {
            Map<?, ?> identity = (Map<?, ?>) entry.getValue();
            assertEquals(identity.get("expected_sha256"), identity.get("historical_input_sha256"));
            assertEquals(Stage0TimelineSupport.sha(Stage0TimelineSupport.REPO.toPath().resolve((String) entry.getKey())),
                    identity.get("current_source_sha256"));
            if (identity.get("historical_original_resource") != null) resources++;
        }
        assertEquals(Stage0TimelineSupport.HISTORICAL_RESOURCES.size(), resources);
    }

    @Test public void missingEachMappedResourceFailsEvenWhenCurrentSourceExists() throws Exception {
        Object original = Stage0TimelineSupport.baseline().get("fixture_identities");
        for (Map.Entry<String, String> entry : Stage0TimelineSupport.HISTORICAL_RESOURCES.entrySet()) {
            assertTrue(Files.isRegularFile(Stage0TimelineSupport.REPO.toPath().resolve(entry.getKey())));
            AssertionError failure = assertThrows(AssertionError.class, () -> Stage0TimelineSupport.baseline(
                    name -> name.equals(entry.getValue()) ? null : Stage0TimelineSupport.class.getResourceAsStream(name)));
            assertTrue(failure.getMessage().contains("missing fixed historical input: " + entry.getKey()));
        }
        assertEquals(original, Stage0TimelineSupport.baseline().get("fixture_identities"));
    }

    @Test public void modifiedEachMappedResourceFailsIncludingCommentOnlyChanges() throws Exception {
        Object original = Stage0TimelineSupport.baseline().get("fixture_identities");
        for (Map.Entry<String, String> entry : Stage0TimelineSupport.HISTORICAL_RESOURCES.entrySet()) {
            byte[] bytes;
            try (InputStream input = Stage0TimelineSupport.class.getResourceAsStream(entry.getValue())) {
                assertNotNull(input);
                byte[] originalBytes = input.readAllBytes();
                byte[] comment = "\n// modified historical comment\n".getBytes(StandardCharsets.UTF_8);
                bytes = java.util.Arrays.copyOf(originalBytes, originalBytes.length + comment.length);
                System.arraycopy(comment, 0, bytes, originalBytes.length, comment.length);
            }
            AssertionError failure = assertThrows(AssertionError.class, () -> Stage0TimelineSupport.baseline(
                    name -> name.equals(entry.getValue()) ? new ByteArrayInputStream(bytes)
                            : Stage0TimelineSupport.class.getResourceAsStream(name)));
            assertTrue(failure.getMessage().contains("frozen fixture changed: " + entry.getKey()));
        }
        assertEquals(original, Stage0TimelineSupport.baseline().get("fixture_identities"));
    }

    @Test public void currentJava17CommentsRemainSeparateFromHistoricalText() throws Exception {
        for (String name : new String[]{"Stage0MonitorRecording.java", "Stage0PcControlBridge.java"}) {
            String file = "core/src/test/java/top/weixiansen574/hybridfilexfer/core/stage0/" + name;
            String current = Files.readString(Stage0TimelineSupport.REPO.toPath().resolve(file));
            assertTrue(current.contains("Java 17"));
            try (InputStream input = Stage0TimelineSupport.class.getResourceAsStream(
                    Stage0TimelineSupport.HISTORICAL_RESOURCES.get(file))) {
                assertNotNull(input);
                String historical = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(historical.contains("Java 8"));
                assertFalse(historical.contains("Java 17"));
            }
        }
    }
}
