package com.jujin.harness.app.diagnosis.handler;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code GET /api/analysis/{code}/report} 的存量记录映射：默认路径不再重跑 DAG，
 * 所以"记录 → DiagnosisResult"必须是纯函数且对脏记录免疫。
 */
class ReportHandlersTest {

    private static Map<String, Object> fullRecord() {
        var r = new LinkedHashMap<String, Object>();
        r.put("code", "000858");
        r.put("name", "五粮液");
        r.put("date", "2026-11-20");
        r.put("decision", "BUY");
        r.put("confidence", 72);
        r.put("position", 15);
        r.put("reasoning", "基本面稳健，估值合理");
        r.put("debateSummary", "多方占优");
        r.put("investmentPlan", "分批建仓");
        r.put("tradingPlan", "回踩 150 加仓");
        r.put("riskDebateSummary", "风险可控");
        r.put("keyFactor", "毛利率回升");
        r.put("dissentRuling", "采纳多方");
        r.put("invalidation", "跌破 140");
        r.put("confidenceBasis", "历史胜率 65%");
        r.put("degraded", "true");
        r.put("orchestration", "dag");
        r.put("assumptions", "- 需求稳定\n- 库存健康");
        return r;
    }

    @Test
    void mapsStoredRecordToDiagnosisResult() {
        var d = ReportHandlers.fromRecord(fullRecord());

        assertEquals("000858", d.ticker());
        assertEquals("五粮液", d.tickerName());
        assertEquals("2026-11-20", d.date());
        assertEquals(DiagnosisResult.Decision.BUY, d.decision());
        assertEquals(0, new BigDecimal("72").compareTo(d.confidence()));
        assertEquals(0, new BigDecimal("15").compareTo(d.position()));
        assertEquals("基本面稳健，估值合理", d.reasoning());
        assertEquals("多方占优", d.debateSummary());
        assertEquals("分批建仓", d.investmentPlan());
        assertEquals("回踩 150 加仓", d.tradingPlan());
        assertEquals("风险可控", d.riskDebateSummary());
        assertEquals("毛利率回升", d.keyFactor());
        assertEquals("采纳多方", d.dissentRuling());
        assertEquals("跌破 140", d.invalidation());
        assertEquals("历史胜率 65%", d.confidenceBasis());
        assertTrue(d.analystReports().isEmpty(), "存量记录不带分析师正文快照 → 空列表");
        assertNull(d.stockInfo(), "分类元数据缺省 null（模板不用）");
        assertEquals("dag", d.orchestration(), "stored orchestration must survive parsing");
        assertEquals("- 需求稳定\n- 库存健康", d.assumptions());
        var v2 = com.jujin.harness.diagnosis.report.DiagnosisReportV2.of(d);
        assertEquals(2, v2.claims().stream().filter(c -> "assumption".equals(c.kind())).count());
    }

    @Test
    void unknownDecisionFallsBackToHoldAndKeepsRawText() {
        var r = fullRecord();
        r.put("decision", "STRONG_BUY");   // 非合法档位

        var d = assertDoesNotThrow(() -> ReportHandlers.fromRecord(r));
        assertEquals(DiagnosisResult.Decision.HOLD, d.decision());
        assertTrue(d.reasoning().startsWith("[原始决策: STRONG_BUY]"), d.reasoning());
        assertTrue(d.reasoning().contains("基本面稳健"), "原文推理必须保留");
    }

    @Test
    void dirtyNumbersAndMissingFieldsFallBackWithoutThrowing() {
        var r = new LinkedHashMap<String, Object>();
        r.put("code", "600519");
        r.put("decision", "hold");        // 小写也认
        r.put("confidence", "abc");       // 非法数值
        r.put("position", "12.5");        // 字符串数值
        r.put("degraded", true);          // 布尔而非字符串

        var d = assertDoesNotThrow(() -> ReportHandlers.fromRecord(r));
        assertEquals(DiagnosisResult.Decision.HOLD, d.decision());
        assertEquals(0, BigDecimal.ZERO.compareTo(d.confidence()), "非法 confidence → 0");
        assertEquals(0, new BigDecimal("12.5").compareTo(d.position()));
        assertEquals("", d.reasoning());
        assertEquals("", d.keyFactor());
        assertEquals("", d.date());
    }

    @Test
    void nullRecordAndEmptyRecordAreSafe() {
        assertDoesNotThrow(() -> ReportHandlers.fromRecord(null));
        var d = ReportHandlers.fromRecord(Map.of());
        assertEquals("", d.ticker());
        assertEquals(DiagnosisResult.Decision.HOLD, d.decision());
        assertEquals(0, BigDecimal.ZERO.compareTo(d.confidence()));
    }

    @Test
    void restoresEvidencePackFromStoredJson() {
        var r = fullRecord();
        var pack = new AnalysisEvidencePack("analysis-evidence-v1", "000858", "2026-11-20",
            "value", "snap-1", 72.0, 0.9, Map.of("fundamental", 80.0),
            Map.of("ROE", 2.5), List.of(), "", List.of());
        r.put("evidencePack", pack.toJsonString());
        var d = ReportHandlers.fromRecord(r);
        assertNotNull(d.evidencePack());
        assertEquals("snap-1", d.evidencePack().snapshotId());
        assertEquals(2.5, d.evidencePack().factorContributions().get("ROE"));
    }

    @Test
    void legacyRecordWithoutEvidencePackStaysNull() {
        assertNull(ReportHandlers.fromRecord(fullRecord()).evidencePack());
    }

    @Test
    void refreshOnlyWhenExplicitlyTruthy() {
        assertTrue(ReportHandlers.refreshRequested("1"));
        assertTrue(ReportHandlers.refreshRequested("true"));
        assertTrue(ReportHandlers.refreshRequested(" TRUE "));
        assertFalse(ReportHandlers.refreshRequested(null), "缺省 → 存量路径");
        assertFalse(ReportHandlers.refreshRequested(""));
        assertFalse(ReportHandlers.refreshRequested("0"));
        assertFalse(ReportHandlers.refreshRequested("false"));
    }
}
