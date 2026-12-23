package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.market.Market;
import com.jujin.harness.strategy.StockScore;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisEvidenceServiceTest {

    @Test
    void styleMappingMatchesScoringProfiles() {
        assertEquals("value", AnalysisEvidenceService.normalizeStyle("value"));
        assertEquals("momentum", AnalysisEvidenceService.normalizeStyle("trend"));
        assertEquals("garp", AnalysisEvidenceService.normalizeStyle("growth"));
        assertEquals("aigu", AnalysisEvidenceService.normalizeStyle("quant"));
    }

    @Test
    void buildsDeterministicFactorEvidenceFromScore() {
        var coverage = new LinkedHashMap<String, Double>();
        coverage.put("value", 0.74);
        var missing = new LinkedHashMap<String, List<String>>();
        missing.put("value", List.of("GROSS_MARGIN"));
        var contributions = new LinkedHashMap<String, Map<String, Double>>();
        contributions.put("value", Map.of("ROE", 3.2, "PB", -1.2));
        var score = new StockScore("600519", "贵州茅台", "白酒",
            55, 81, 50, 45, 78, 61, 67, 75, 30, 65, 42,
            Map.of(), coverage, missing, contributions);

        var a = AnalysisEvidenceService.fromScore("600519", LocalDate.of(2026, 12, 23),
            "value", "value", score, "2026-12-23T01:00:00Z", List.of("analytics-manifest-missing"));
        var b = AnalysisEvidenceService.fromScore("600519", LocalDate.of(2026, 12, 23),
            "value", "value", score, "2026-12-23T01:00:00Z", List.of("analytics-manifest-missing"));

        assertEquals(a.snapshotId(), b.snapshotId(), "同一输入必须得到同一快照 ID");
        assertEquals(78.0, a.compositeScore(), 0.0001);
        assertEquals(0.74, a.coverage(), 0.0001);
        assertEquals(3.2, a.factorContributions().get("ROE"));
        assertTrue(a.flags().contains("low-coverage"));
        assertTrue(a.flags().contains("missing-factors"));
        assertTrue(a.flags().contains("analytics-manifest-missing"));
        assertTrue(a.promptText().contains("ROE +3.20"));
    }

    @Test
    void missingScoreEngineDegradesToFlaggedEmptyPack() {
        var p = new AnalysisEvidenceService(null).build("600519", Market.CN, "value");
        assertNotNull(p);
        assertNull(p.compositeScore());
        assertTrue(p.flags().contains("score-engine-unavailable"));
    }
}
