package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DiagnosisRunModeTest {
    @Test
    void quickAndPmLoopHaveOneCanonicalModeAtServiceBoundary() {
        assertEquals("pm-loop", DiagnosisRunService.canonicalMode("quick"));
        assertEquals("pm-loop", DiagnosisRunService.canonicalMode("pm"));
        assertEquals("pm-loop", DiagnosisRunService.canonicalMode("pm-loop"));
        assertEquals("light", DiagnosisRunService.canonicalMode("light"));
        assertEquals("full", DiagnosisRunService.canonicalMode("unknown"));
        var req = new DiagnosisRunService.Request(Market.CN, "600519",
            InvestStyleProfile.of("momentum"), "quick", null, null, null, true);
        assertEquals("pm-loop", req.mode());
    }
}
