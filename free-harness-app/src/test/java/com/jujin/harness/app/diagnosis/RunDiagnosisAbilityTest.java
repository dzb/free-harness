package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.diagnosis.DiagnosisInFlight;
import com.jujin.harness.diagnosis.DiagnosisProgressRegistry;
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
        assertEquals("/api/analysis/600519", m.get("report_url"));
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
        assertTrue(text.contains("/api/analysis/600519"), "必须给 report_url");
        assertFalse(text.contains("analystReports"), "完整报告不入返回");
    }

    @Test
    void cachedFormatWorks() {
        String text = RunDiagnosisAbility.formatCached("600519",
            Map.of("decision", "HOLD", "confidence", 0.66, "summary", "缓存摘要"), 12);
        assertTrue(text.contains("命中当日缓存"));
        assertTrue(text.contains("HOLD"));
        assertTrue(text.contains("缓存摘要"));
        assertTrue(text.contains("/api/analysis/600519"));
    }

    // ── 超时 / 防重入文案 ───────────────────────────────────

    @Test
    void runningPayloadShape() {
        var a = ability(null);
        String json = a.runningPayload("600519", "贵州茅台", "light", null);
        assertTrue(json.contains("\"state\":\"running\""));
        assertTrue(json.contains("\"code\":\"600519\""));
        assertTrue(json.contains("\"mode\":\"light\""));
        assertTrue(json.contains("get_latest_diagnosis"), "必须告诉模型下一步查结果");
    }

    @Test
    void inFlightPayloadReportsElapsed() {
        var a = ability(null);
        DiagnosisInFlight.begin("CN", "600519", "trend", "light");
        try {
            String json = a.inFlightPayload("600519", "贵州茅台", "light");
            assertTrue(json.contains("\"state\":\"running\""));
            assertTrue(json.contains("\"elapsedMs\":"));
            assertTrue(json.contains("不要重复发起"), "在途时必须明确劝阻重复发起");
        } finally {
            DiagnosisInFlight.end("CN", "600519", "trend", "light");
        }
    }

    @Test
    void inFlightPayloadReportsActualRunningModeNotRequestedMode() {
        var a = ability(null);
        DiagnosisInFlight.begin("CN", "600519", "momentum", "full");
        try {
            var json = a.inFlightPayload("600519", "贵州茅台", "light");
            var o = JsonUtils.parseObject(json);
            assertEquals("light", o.getString("requestedMode"));
            var list = o.getArray("inFlight");
            assertEquals(1, list.size());
            assertEquals("full", list.getObject(0).getString("mode"));
            assertEquals("momentum", list.getObject(0).getString("style"));
            assertTrue(o.getLong("timeoutMs") > 0);
        } finally {
            DiagnosisInFlight.end("CN", "600519", "momentum", "full");
        }
    }

    @Test
    void differentDepthIsNotBlockedByTheFastPrecheck() {
        DiagnosisInFlight.begin("CN", "600519", "momentum", "full");
        try {
            assertFalse(RunDiagnosisAbility.sameKeyActive("600519", "light"),
                "full 在途时 light 应允许启动（与 DiagnosisRunService 的 key 合同一致）");
            assertTrue(RunDiagnosisAbility.sameKeyActive("600519", "full"),
                "同 (style,mode) 的重复提交才应被快速挡回");
        } finally {
            DiagnosisInFlight.end("CN", "600519", "momentum", "full");
        }
    }

    @Test
    void runningPayloadCarriesBudgetAndProgressHint() {
        var a = ability(null);
        var o = JsonUtils.parseObject(a.runningPayload("600519", "贵州茅台", "full", null));
        assertEquals("running", o.getString("state"));
        assertTrue(o.getLong("timeoutMs") > 0);
        assertTrue(o.getString("hint").contains("get_diagnosis_progress"));
    }

    @Test
    void cancelDiagnosisToolRequestsCancelForActiveRun() throws Exception {
        var a = ability(null);
        var run = DiagnosisProgressRegistry.begin("CN", "600519", "momentum", "full", 60_000L);
        try {
            var def = a.tools(null).stream()
                .filter(d -> d.name().equals("cancel_diagnosis")).findFirst().orElseThrow();
            var out = def.execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));
            assertTrue(out.contains("cancelling"), out);
            assertEquals("cancelling", run.state());
            assertTrue(run.cancelRequested());
        } finally {
            DiagnosisProgressRegistry.resetForTests();
        }
    }

    @Test
    void inFlightRegistryTracksPerCode() {
        assertFalse(DiagnosisInFlight.inFlightFor("CN", "000001"));
        assertTrue(DiagnosisInFlight.begin("CN", "000001", "trend", "light"));
        assertTrue(DiagnosisInFlight.inFlightFor("CN", "000001"));
        assertTrue(DiagnosisInFlight.startedAtMs("CN", "000001").isPresent());
        assertTrue(DiagnosisInFlight.elapsedMs("CN", "000001").orElse(-1) >= 0);
        DiagnosisInFlight.end("CN", "000001", "trend", "light");
        assertFalse(DiagnosisInFlight.inFlightFor("CN", "000001"));
        assertTrue(DiagnosisInFlight.startedAtMs("CN", "000001").isEmpty());
    }

    @Test
    void toolDefinitionDeclaresParamsAndTimeout() {
        var defs = ability(null).tools(null);
        var run = defs.stream().filter(d -> d.name().equals("run_diagnosis")).findFirst().orElseThrow();
        assertTrue(run.description().contains("诊断"));
        assertTrue(run.description().contains("名称"), "描述要说明可以只给名称");
        assertTrue(run.description().contains("立即返回"), "描述必须说明异步语义");
        assertTrue(run.description().contains("不要重复发起"), "描述必须劝阻重复发起");
        assertTrue(run.inputSchema().contains("\"depth\""), "depth 参数要暴露");
        assertTrue(run.inputSchema().contains("\"name\""), "name 参数要暴露");
        assertTrue(run.inputSchema().contains("\"waitSeconds\""), "waitSeconds 参数要暴露");
    }

    @Test
    void completionMessageShowsSuccessAndFailure() {
        var success = result(DiagnosisResult.Decision.HOLD, new BigDecimal("0.72"),
            new BigDecimal("15"), "估值合理，等待信号", "现金流稳", "跌破支撑则失效");
        var ok = RunDiagnosisAbility.completionMessage("600519", "贵州茅台", "full", 12345,
            new DiagnosisRunService.Outcome(java.util.Optional.empty(), success), null);
        assertTrue(ok.contains("后台诊断完成"), ok);
        assertTrue(ok.contains("full"), ok);
        assertTrue(ok.contains("HOLD"), ok);
        assertTrue(ok.contains("600519"), ok);
        String fail = RunDiagnosisAbility.completionMessage("600519", "贵州茅台", "full", 12345,
            null, new java.io.IOException("request timed out"));
        assertTrue(fail.contains("后台诊断失败"), fail);
        assertTrue(fail.contains("request timed out"), fail);
    }

    @Test
    void completionNoticeIsPostedAfterAsyncFutureCompletes() {
        var captured = new java.util.concurrent.atomic.AtomicReference<String>();
        DiagnosisChatNotifier notifier = (sessionId, text) -> {
            captured.set(sessionId + "\n" + text);
            return true;
        };
        var a = new RunDiagnosisAbility(null, null, new DiagnosisEventFeed(), null, null, null, notifier);
        var f = new java.util.concurrent.CompletableFuture<DiagnosisRunService.Outcome>();
        a.notifyCompletionWhenDone(f, "sess-1", "600519", "贵州茅台", "full",
            System.currentTimeMillis() - 2000);
        assertNull(captured.get(), "未完成前不得提前写助手消息");
        var r = result(DiagnosisResult.Decision.BUY, new BigDecimal("0.8"),
            new BigDecimal("30"), "趋势确认", "量价", "破位失效");
        f.complete(new DiagnosisRunService.Outcome(java.util.Optional.empty(), r));
        assertNotNull(captured.get());
        assertTrue(captured.get().startsWith("sess-1\n"), captured.get());
        assertTrue(captured.get().contains("后台诊断完成"), captured.get());
        assertTrue(captured.get().contains("BUY"), captured.get());
    }

    @Test
    void heavyDiagnosisRunUsesOwnerOptInButCancelStaysLightAutoAllow() {
        var a = new RunDiagnosisAbility(null, null);
        assertTrue(a.autoAllow("run_diagnosis", false), "run_diagnosis 原本已有显式 autoAllow");
        assertTrue(a.autoAllowHeavy("run_diagnosis", false), "HEAVY 仅限并发，不应再逐次审批");
        assertTrue(a.autoAllow("cancel_diagnosis", false));
    }
}
