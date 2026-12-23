package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DiagnosisRunModeTest {
    @Test
    void quickAndPmLoopHaveOneCanonicalModeAtServiceBoundary() {
        assertEquals("pm-loop", DiagnosisRunService.canonicalMode("quick"));
        assertEquals("pm-loop", DiagnosisRunService.canonicalMode("pm"));
        assertEquals("pm-loop", DiagnosisRunService.canonicalMode("pm-loop"));
        assertEquals("light", DiagnosisRunService.canonicalMode("light"));
        assertEquals("full", DiagnosisRunService.canonicalMode("unknown"));
        java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse> observer = u -> {};
        var req = new DiagnosisRunService.Request(Market.CN, "600519",
            InvestStyleProfile.of("momentum"), "quick", "acct", null, "att", true,
            java.util.List.of("img.png"), observer);
        assertEquals("pm-loop", req.mode());
        var fresh = req.withoutCache();
        assertFalse(fresh.useCache());
        assertEquals(req.mode(), fresh.mode());
        assertEquals("acct", fresh.account());
        assertEquals(req.imageDataUrls(), fresh.imageDataUrls());
        assertSame(req.toolObserver(), fresh.toolObserver());
        assertEquals("att", fresh.attachmentText());
    }
}
