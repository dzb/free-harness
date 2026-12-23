package com.jujin.harness.diagnosis.report;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ReportGeneratorEvidenceTest {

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
