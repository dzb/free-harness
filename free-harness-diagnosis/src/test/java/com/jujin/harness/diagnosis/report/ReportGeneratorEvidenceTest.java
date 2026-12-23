package com.jujin.harness.diagnosis.report;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReportGeneratorEvidenceTest {

    @Test
    void reportV2LinksClaimsToEvidenceSnapshot() {
        var base = new DiagnosisResult("600519", "贵州茅台", "2026-12-23",
            DiagnosisResult.Decision.HOLD, new BigDecimal("60"), "reason",
            List.of(), "", "", "", "", new BigDecimal("10"), null, "ROE 回升",
            "", "跌破 140", "数据覆盖率 90%", "- 需求稳定\n- 库存健康", List.of(), false);
        var pack = new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "snap-v2", 70.0, 0.9,
            Map.of("fundamental", 80.0), Map.of("ROE", 3.0), List.of(), "", List.of());
        var rpt = DiagnosisReportV2.of(base.withEvidencePack(pack));
        assertEquals(DiagnosisReportV2.SCHEMA_VERSION, rpt.schemaVersion());
        assertEquals("snap-v2", rpt.evidenceSnapshotId());
        assertTrue(rpt.claims().stream().anyMatch(c -> "key_factor".equals(c.kind())),
            "keyFactor should be an explicit claim");
        assertTrue(rpt.claims().stream().allMatch(c -> c.evidenceRefs().contains("evidence:snap-v2")),
            "all claims should reference the fixed evidence snapshot");
        assertEquals(rpt.claims().size(), rpt.dataQuality().claimsWithEvidence());
        assertEquals(2, rpt.assumptions().size());
        assertTrue(rpt.toJson().containsKey("claims"));
    }

    @Test
    void reportV2MarksMissingEvidencePackRatherThanFakingIt() {
        var base = new DiagnosisResult("600519", "贵州茅台", "2026-12-23",
            DiagnosisResult.Decision.HOLD, new BigDecimal("60"), "reason",
            List.of(), "", "", "", "", new BigDecimal("10"), null, "", "", "", "");
        var rpt = DiagnosisReportV2.of(base);
        assertEquals("", rpt.evidenceSnapshotId());
        assertTrue(rpt.dataQuality().flags().contains("no-evidence-pack"));
        assertTrue(rpt.claims().isEmpty(), "empty fields must not become invented claims");
    }

    @Test
    void reportV2DoesNotCiteAnUnavailableEvidencePack() {
        var base = new DiagnosisResult("600519", "贵州茅台", "2026-12-23",
            DiagnosisResult.Decision.HOLD, new BigDecimal("60"), "reason",
            List.of(), "", "", "", "", new BigDecimal("10"), null, "ROE 回升",
            "", "跌破 140", "数据覆盖率 90%", "- 需求稳定", List.of(), false);
        var pack = AnalysisEvidencePack.unavailable("600519", "2026-12-23", "value",
            List.of("score-engine-unavailable"));
        var rpt = DiagnosisReportV2.of(base.withEvidencePack(pack));
        assertEquals(0, rpt.dataQuality().claimsWithEvidence());
        assertTrue(rpt.claims().stream().allMatch(c -> c.evidenceRefs().isEmpty()));
        assertTrue(rpt.dataQuality().flags().contains("evidence-unavailable"));
        assertEquals("", rpt.evidenceSnapshotId());
    }

    @Test
    void htmlShowsDeterministicEvidencePackSection() {
        var base = new DiagnosisResult("600519", "贵州茅台", "2026-12-23",
            DiagnosisResult.Decision.HOLD, new BigDecimal("60"), "reason",
            List.of(), "", "", "", "", new BigDecimal("10"), null, "", "", "", "");
        var pack = new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, "600519",
            "2026-12-23", "value", "snap-html", 70.0, 0.9,
            Map.of("fundamental", 80.0), Map.of("ROE", 3.0), List.of(), "", List.of());
        var html = ReportGenerator.toHtml(base.withEvidencePack(pack));
        assertTrue(html.contains("因子证据包（宿主计算）"), "report should show evidence section");
        assertTrue(html.contains("snap-html"));
        assertTrue(html.contains("ROE +3.00"));
        assertTrue(html.contains("不得自行重算"));
    }
}
