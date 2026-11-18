package com.jujin.harness.app;
import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.diagnosis.DiagnosisResult.AnalystReport;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Board;
import com.jujin.harness.market.Exchange;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockInfo;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * History must restore the whole report — not just the headline decision.
 * Regression origin: only decision/confidence/position/reasoning were persisted,
 * so the plan, trading plan and debate transcripts were lost on reload.
 */
class DiagnosisHistoryRoundTripTest {

    private static DiagnosisResult sample() {
        var identity = StockIdentity.of("600519", "贵州茅台", Market.CN);
        var info = new StockInfo(identity, Exchange.SSE, Board.MAIN, "贵州", "白酒",
            List.of("国企改革", "大消费"));
        return new DiagnosisResult(
            "600519", "贵州茅台", "2026-09-16",
            DiagnosisResult.Decision.OVERWEIGHT, new BigDecimal("72"), "核心推理文本",
            List.of(new AnalystReport("role_market", "技术面摘要", "bullish", 80)),
            "多轮辩论全文", "投资计划全文", "交易方案全文", "风险辩论全文",
            new BigDecimal("30"), info,
            "放量突破确认趋势", "采纳多方证据", "跌破MA20且量能萎缩", "信号一致性高");
    }

    @Test
    void fullReportSurvivesPersistAndReload(@TempDir Path appDir) {
        var store = new JsonlDiagnosisStore(appDir);
        var result = sample();
        store.save(result, Market.CN, "value");

        List<Map<String, Object>> recent = store.loadRecent("600519", Market.CN, "value", 5);
        assertEquals(1, recent.size(), "one history entry expected");
        Map<String, Object> e = recent.get(0);

        assertEquals("OVERWEIGHT", e.get("decision"));
        assertEquals("核心推理文本", e.get("reasoning"));
        // The full bodies must round-trip:
        assertEquals("投资计划全文", e.get("investmentPlan"));
        assertEquals("交易方案全文", e.get("tradingPlan"));
        assertEquals("风险辩论全文", e.get("riskDebateSummary"));
        assertEquals("多轮辩论全文", e.get("debateSummary"));
        // Classification metadata must round-trip too:
        assertEquals("白酒", e.get("industry"));
        assertEquals(Board.MAIN.label(), e.get("board"));
        assertEquals("贵州", e.get("area"));
        assertEquals("国企改革, 大消费", e.get("conceptTags"));
        // PM decision detail must round-trip as well:
        assertEquals("放量突破确认趋势", e.get("keyFactor"));
        assertEquals("采纳多方证据", e.get("dissentRuling"));
        assertEquals("跌破MA20且量能萎缩", e.get("invalidation"));
        assertEquals("信号一致性高", e.get("confidenceBasis"));
        // Analyst reports are stored as a JSON string for per-role memory.
        assertNotNull(e.get("analystReports"));
        assertTrue(((String) e.get("analystReports")).contains("技术面摘要"));
    }

    @Test
    void legacyEntriesWithoutNewFieldsStillParse(@TempDir Path appDir) throws Exception {
        var store = new JsonlDiagnosisStore(appDir);
        Path dir = appDir.resolve("store/diagnosis/history");
        java.nio.file.Files.createDirectories(dir);
        // A pre-upgrade entry: no plan/debate/metadata fields at all.
        String legacy = "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"date\":\"2026-01-01\","
            + "\"decision\":\"HOLD\",\"confidence\":55,\"position\":0,"
            + "\"reasoning\":\"旧推理\",\"investStyle\":\"value\",\"timestamp\":\"2026-01-01T00:00:00Z\"}";
        java.nio.file.Files.writeString(dir.resolve("CN_600519.jsonl"), legacy + "\n");

        List<Map<String, Object>> recent = store.loadRecent("600519", Market.CN, "value", 5);
        assertEquals(1, recent.size());
        assertEquals("HOLD", recent.get(0).get("decision"));
        assertNull(recent.get(0).get("investmentPlan"), "absent fields must not be fabricated");
    }
}
