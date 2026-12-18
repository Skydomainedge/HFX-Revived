package top.weixiansen574.hybridfilexfer.pc.engine;

import java.util.Collections;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class LifecyclePairingConfigTest {
    @Test
    public void ordinaryLaunchKeepsNicSelection() {
        for (String value : new String[]{null, "", "0", "true", "192.0.2.1"}) {
            PcEngineRuntime.EngineConfig cfg = new PcEngineRuntime.EngineConfig();
            PcEngineMain.configureLifecyclePairing(cfg, value);
            assertNull(cfg.overrideQrCandidateIps);
        }
    }

    @Test
    public void lifecycleLaunchAdvertisesOnlyLoopback() {
        PcEngineRuntime.EngineConfig cfg = new PcEngineRuntime.EngineConfig();
        PcEngineMain.configureLifecyclePairing(cfg, "1");
        assertEquals(Collections.singletonList("127.0.0.1"), cfg.overrideQrCandidateIps);
    }
}
