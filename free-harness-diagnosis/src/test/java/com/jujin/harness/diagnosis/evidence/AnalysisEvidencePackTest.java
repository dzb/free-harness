package com.jujin.harness.diagnosis.evidence;

import org.junit.jupiter.api.Test;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisEvidencePackTest {

    private static AnalysisEvidencePack pack() {
        var dims = new LinkedHashMap<String, Double>();
        dims.put("fundamental", 81.0);
        dims.put("technical", 56.5);
        var contributions = new LinkedHashMap<String, Double>();
        contributions.put("ROE", 3.2);
        contributions.put("PB", -1.2);
        return new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "sha-1", 78.5, 0.86, dims, contributions,
            List.of("PE"), "2026-12-23T01:00:00Z", List.of("low-coverage"));
    }

    @Test
    void jsonRoundTripPreservesEvidence() {
        var p = pack();
        var back = AnalysisEvidencePack.fromJsonString(p.toJsonString());

        assertEquals(p, back);
        assertEquals(p.factorContributions().get("ROE"), back.factorContributions().get("ROE"));
        assertEquals("sha-1", back.snapshotId());
    }

    @Test
    void promptTextIsDeterministicAndStatesInvariant() {
        var text = pack().promptText();
        assertTrue(text.contains("asOf=2026-12-23"));
        assertTrue(text.contains("ROE +3.20"), text);
        assertTrue(text.contains("PB -1.20"), text);
        assertTrue(text.contains("缺失因子: PE"));
        assertTrue(text.contains("不得自行重算"), text);
    }

    @Test
    void crossSectionContextRoundTripsJson() {
        var c = new AnalysisEvidencePack.CrossSectionContext("2026-12-23", "白酒", 5000, 20,
            0.02, 0.08, 73.5, 60.0, 0.01, 0.55, 0.09, 0.03, 0.6, List.of());
        var p = new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "sha-cs", 71.0, 0.9, Map.of("fundamental", 80.0),
            Map.of("ROE", 3.0), List.of(), "", List.of(), c);
        var back = AnalysisEvidencePack.fromJsonString(p.toJsonString());
        assertEquals(p, back);
        assertEquals(73.5, back.crossSection().marketPercentile20d());
        assertTrue(p.promptText().contains("全市场分位=73.50"), p.promptText());
    }

    @Test
    void customFactorEvidenceRoundTrips() {
        var cf = new AnalysisEvidencePack.CustomFactorEvidence("custom:quality_x@1", "质量X",
            "published", "sha-src", 80.0, 75.0, "2026-12-23");
        var p = new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "snap-cf", 71.0, 0.9, Map.of(), Map.of(),
            List.of(), "", List.of(), null, List.of(cf));
        var back = AnalysisEvidencePack.fromJsonString(p.toJsonString());
        assertEquals(p, back);
        assertTrue(p.promptText().contains("custom:quality_x@1"));
    }

    @Test
    void conditionalBaselineRoundTripsAndAppearsInPrompt() {
        var b = new AnalysisEvidencePack.ConditionalBaseline("2026-12-23", "HS300",
            "trailing_20d_return_quintile=4", 20, 1000, 86, 5,
            0.04, 0.6, 0.02, -0.03, 0.07, 0.54, 0.01, List.of("overlapping-windows"));
        var p = new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "snap-cb", 71.0, 0.9, Map.of(), Map.of(),
            List.of(), "", List.of(), null, List.of(), b);
        var back = AnalysisEvidencePack.fromJsonString(p.toJsonString());
        assertEquals(p, back);
        assertTrue(p.promptText().contains("历史条件基准(HS300"), p.promptText());
    }

    @Test
    void unavailablePackCannotPretendToHaveScore() {
        var p = AnalysisEvidencePack.unavailable("600519", "2026-12-23", "value",
            List.of("analytics-manifest-missing"));
        assertNull(p.compositeScore());
        assertTrue(p.flags().contains("analytics-manifest-missing"));
        assertTrue(p.promptText().contains("不可用"));
        assertNull(AnalysisEvidencePack.fromJsonString("not-json"));
        assertNull(AnalysisEvidencePack.fromJsonString(null));
    }

    @Test
    void promptTextCapsLongEvidenceWithExplicitMarker() {
        var cf = new AnalysisEvidencePack.CustomFactorEvidence(
            "custom:long@1", "x".repeat(1200), "published", "sha", 72.0, 65.0, "2026-12-23");
        var p = new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "snap-long", 71.0, 0.9, Map.of(), Map.of(),
            List.of(), "", List.of(), null, List.of(cf));
        String full = p.promptText();
        String capped = p.promptText(500);
        assertTrue(full.length() > 500);
        assertTrue(capped.length() <= 500, "bounded prompt text must respect the character cap");
        assertTrue(capped.contains("证据文本已截断"), capped);
        assertTrue(capped.contains("asOf=2026-12-23"), "prefix information stays available");
        assertEquals(full, p.promptText(100_000));
    }

}
