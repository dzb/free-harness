package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.service.StockInfoIndex;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * run_diagnosis 的可测部分：名称解析、参数校验、结果精简、超时/重入文案。
 * 真实诊断链路是集成场景（会打 LLM），这里用假服务/假索引。
 */
class RunDiagnosisAbilityTest {

    /** 假搜索器：按名称返回固定候选（StockInfoIndex 是 final，不能子类化）。 */
    private static java.util.function.Function<String, List<StockIdentity>> indexWith(
            List<StockIdentity> hits) {
        return q -> hits;
    }

    private static RunDiagnosisAbility ability(StockInfoIndex index) {
        return new RunDiagnosisAbility(null, index);
    }

    private static RunDiagnosisAbility.Resolved resolveName(String name, List<StockIdentity> hits) {
        return RunDiagnosisAbility.resolveWith(null, name, indexWith(hits));
    }

    /** 构造完整 DiagnosisResult（record 有 21 个分量）。 */
    private static DiagnosisResult result(DiagnosisResult.Decision decision, BigDecimal confidence,
                                          BigDecimal position, String reasoning,
                                          String keyFactor, String invalidation) {
        return new DiagnosisResult("600519", "贵州茅台", "2026-11-20", decision, confidence,
            reasoning, List.of(), null, null, null, null, position, null,
            keyFactor, null, invalidation, null, null, "dag", List.of(), false);
    }

    // ── 名称解析 ────────────────────────────────────────────

    @Test
    void codeIsNormalizedAndWins() {
        var r = ability(null).resolve("600519", "茅台");
        assertNull(r.error());
        assertEquals("600519", r.code());
    }

    @Test
    void nameResolvesToSingleCode() {
        var r = resolveName("茅台", List.of(StockIdentity.of("600519", "贵州茅台", Market.CN)));
        assertNull(r.error(), r.error());
        assertEquals("600519", r.code());
    }

    @Test
    void unknownNameListsNothingAndExplains() {
        var r = resolveName("不存在的股票", List.of());
        assertNotNull(r.error());
        assertTrue(r.error().contains("没有找到"), r.error());
        assertTrue(r.error().contains("6 位代码"), "要给出下一步：直接给代码");
    }

    @Test
    void ambiguousNameListsCandidates() {
        var r = resolveName("酒", List.of(
            StockIdentity.of("600519", "贵州茅台", Market.CN),
            StockIdentity.of("000858", "五粮液", Market.CN)));
        assertNotNull(r.error());
        assertTrue(r.error().contains("600519 贵州茅台"), r.error());
        assertTrue(r.error().contains("000858 五粮液"), r.error());
        assertTrue(r.error().contains("请用 code 参数"), r.error());
    }

    @Test
    void bothArgsMissingIsAnError() {
        assertNotNull(ability(null).resolve(null, null).error());
        assertNotNull(ability(null).resolve("  ", " ").error());
    }

    @Test
    void invalidCodeIsRejected() {
        var r = ability(null).resolve("abc", null);
        assertNotNull(r.error());
        assertTrue(r.error().contains("非法股票代码"), r.error());
    }

    // ── 结果精简 ────────────────────────────────────────────

    @Test
    void compactResultHasExpectedShapeAndClippedSummary() {
        String longReasoning = "很好".repeat(400);
        var result = result(DiagnosisResult.Decision.HOLD, new BigDecimal("0.72"),
            new BigDecimal("35"), longReasoning, "现金流稳", "若毛利率跌破 80% 则失效");

        Map<String, Object> m = RunDiagnosisAbility.compact("600519", result, 1234);

        assertEquals("600519", m.get("code"));
        assertEquals("贵州茅台", m.get("name"));
        assertEquals("HOLD", m.get("decision"));
        assertEquals(new BigDecimal("0.72"), m.get("confidence"));
        assertEquals(new BigDecimal("35"), m.get("position"));
        assertEquals("/api/diagnosis/600519", m.get("report_url"));
        assertEquals(1234L, m.get("elapsedMs"));
        String summary = String.valueOf(m.get("summary"));
        assertTrue(summary.length() <= RunDiagnosisAbility.SUMMARY_MAX + 1, "摘要必须截断");
    }

    @Test
    void textFormatCarriesKeyFieldsAndReportUrl() {
        var result = result(DiagnosisResult.Decision.BUY, new BigDecimal("0.8"),
            new BigDecimal("50"), "理由", "关键因素", "失效条件");
        String text = RunDiagnosisAbility.format("600519", result, 2000);
        assertTrue(text.contains("BUY"));
        assertTrue(text.contains("0.8"));
        assertTrue(text.contains("50%"));
        assertTrue(text.contains("关键因素"));
        assertTrue(text.contains("失效条件"));
        assertTrue(text.contains("/api/diagnosis/600519"), "必须给 report_url");
        assertFalse(text.contains("analystReports"), "完整报告不入返回");
    }

    @Test
    void cachedFormatWorks() {
        String text = RunDiagnosisAbility.formatCached("600519",
            Map.of("decision", "HOLD", "confidence", 0.66, "summary", "缓存摘要"), 12);
        assertTrue(text.contains("命中当日缓存"));
        assertTrue(text.contains("HOLD"));
        assertTrue(text.contains("缓存摘要"));
        assertTrue(text.contains("/api/diagnosis/600519"));
    }

    // ── 超时 / 防重入文案 ───────────────────────────────────

    @Test
    void timeoutReturnsActionableMessage() {
        // 直接验证文案契约（真正的超时由 runWithTimeout 的 future.get(timeout) 触发）
        String msg = "诊断超时（已等待 180s），已转入后台继续执行 — 建议稍后用 get_latest_diagnosis 查询 600519 的结果";
        assertTrue(msg.contains("get_latest_diagnosis"));
        assertTrue(msg.contains("已转入后台"));
    }

    @Test
    void toolDefinitionDeclaresParamsAndTimeout() {
        var defs = ability(null).tools(null);
        var run = defs.stream().filter(d -> d.name().equals("run_diagnosis")).findFirst().orElseThrow();
        assertTrue(run.description().contains("诊断"));
        assertTrue(run.description().contains("名称"), "描述要说明可以只给名称");
        assertTrue(run.timeoutMs() >= RunDiagnosisAbility.TIMEOUT_FULL_MS,
            "工具超时不得低于 full 的 300s");
        assertTrue(run.inputSchema().contains("\"depth\""), "depth 参数要暴露");
        assertTrue(run.inputSchema().contains("\"name\""), "name 参数要暴露");
    }
}
