package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * batch_analyze：异步立即返回 / 默认跳过今日 / 防重入；get_batch_status 形状。
 */
class BatchAnalyzeAbilityTest {

    private static final List<String> WATCHLIST = List.of("600519", "000001", "000858");

    /** 账户风格（真实库里账户 invest_style=value，但诊断可能落 momentum）。 */
    private static final String ACCOUNT_STYLE = "value";

    private static BatchAnalyzeAbility ability(List<String> watchlist, Set<String> todayDone,
                                               BatchAnalyzeAbility.Runner runner,
                                               boolean llmReady, BatchAnalyzeTracker tracker) {
        return ability(watchlist, todayDone, runner, llmReady, tracker, ACCOUNT_STYLE);
    }

    private static BatchAnalyzeAbility ability(List<String> watchlist, Set<String> todayDone,
                                               BatchAnalyzeAbility.Runner runner,
                                               boolean llmReady, BatchAnalyzeTracker tracker,
                                               String accountStyle) {
        return BatchAnalyzeAbility.withDeps(
            id -> watchlist,
            (code, mode) -> todayDone.contains(code),
            runner, () -> llmReady, id -> accountStyle, tracker);
    }

    private static BatchAnalyzeAbility.Runner constant(String decision) {
        return (code, style, mode) -> new BatchAnalyzeAbility.Result(decision, 70);
    }

    @Test
    void returnsRunningImmediatelyAndCountsSkippedToday() throws Exception {
        var tracker = new BatchAnalyzeTracker();
        var gate = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        BatchAnalyzeAbility.Runner blocking = (code, style, mode) -> {
            started.countDown();
            gate.await(5, TimeUnit.SECONDS);
            return new BatchAnalyzeAbility.Result("BUY", 70);
        };
        var a = ability(WATCHLIST, Set.of("600519"), blocking, true, tracker);

        long t0 = System.currentTimeMillis();
        var m = JsonUtils.parseObject(a.start("CN", "light", false));
        long elapsed = System.currentTimeMillis() - t0;

        assertEquals("running", m.getString("state"));
        assertEquals(1, m.getInt("skippedToday").intValue(), "今日已诊断过的必须跳过");
        assertEquals(3, m.getInt("total").intValue(), "total = 自选总数 = 跳过 + 待跑");
        assertEquals(2, m.getInt("wouldRunCount").intValue(), "待跑只数单独给");
        assertEquals(3, m.getInt("skippedToday").intValue()
            + m.getInt("wouldRunCount").intValue(), "total 必须等于 跳过 + 待跑");
        assertEquals("light", m.getString("mode"));
        assertTrue(elapsed < 3_000, "必须立即返回（实际 " + elapsed + "ms）");
        assertTrue(started.await(3, TimeUnit.SECONDS), "后台线程应已开始跑");

        // 防重入：同市场已有批次 → 返回进行中，不再发起
        var again = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals("running", again.getString("state"));
        assertTrue(again.getString("hint").contains("已有批量分析在跑"), again.getString("hint"));
        assertEquals(3, again.getInt("total").intValue(), "不得覆盖原批次");

        gate.countDown();
        waitDone(tracker, "CN");
    }

    @Test
    void failedQuickRunStillRunsAgain(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp)
            throws Exception {
        var store = new com.jujin.harness.diagnosis.store.JsonlDiagnosisStore(tmp);
        var today = com.jujin.harness.market.TimeUtils.nowCn().toString();
        var failed = new com.jujin.harness.diagnosis.DiagnosisResult(
            "600519", "测试", today, com.jujin.harness.diagnosis.DiagnosisResult.Decision.HOLD,
            new java.math.BigDecimal("50"), "PM 编排异常", List.of(),
            "debate", "plan", "trade", "risk", new java.math.BigDecimal("10"), null,
            "", "", "", "", "", "pm-loop",
            List.of(com.jujin.harness.diagnosis.DiagnosisResult.FAILED_NODE_PM_LOOP), true);
        store.save(failed, com.jujin.harness.market.Market.CN, "value", "fp-batch-failed");
        assertFalse(BatchAnalyzeAbility.todayDoneOf(store).test("600519", "quick"),
            "失败 quick 不得算今日已完成，否则批量永不重跑");

        var success = new com.jujin.harness.diagnosis.DiagnosisResult(
            "600519", "测试", today, com.jujin.harness.diagnosis.DiagnosisResult.Decision.HOLD,
            new java.math.BigDecimal("55"), "重跑成功", List.of(),
            "debate", "plan", "trade", "risk", new java.math.BigDecimal("10"), null,
            "", "", "", "", "", "pm-loop", List.of(), false);
        store.save(success, com.jujin.harness.market.Market.CN, "value", "fp-batch-failed");
        assertTrue(BatchAnalyzeAbility.todayDoneOf(store).test("600519", "quick"),
            "成功重跑后应恢复批量跳过");
    }

    @Test
    void forceRerunsTodayDoneStocks() {
        var tracker = new BatchAnalyzeTracker();
        var asked = new AtomicInteger();
        var a = ability(WATCHLIST, Set.of("600519", "000001"),
            (code, style, mode) -> { asked.incrementAndGet(); return new BatchAnalyzeAbility.Result("HOLD", 50); },
            true, tracker);

        var m = JsonUtils.parseObject(a.start("CN", "full", true));
        assertEquals(0, m.getInt("skippedToday").intValue(), "force=true 不跳过");
        assertEquals(3, m.getInt("total").intValue());
        assertEquals(3, m.getInt("wouldRunCount").intValue());
        waitDone(tracker, "CN");
        assertEquals(3, asked.get());
    }

    @Test
    void allSkippedFinishesAsDone() {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.copyOf(WATCHLIST), constant("BUY"), true, tracker);

        var m = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals("done", m.getString("state"));
        assertEquals(3, m.getInt("total").intValue(), "全跳过时 total 仍是自选总数");
        assertEquals(0, m.getInt("wouldRunCount").intValue());
        assertEquals(3, m.getInt("skippedToday").intValue());
        assertTrue(m.getString("hint").contains("force"));
        assertFalse(tracker.running("CN"));
    }

    @Test
    void llmNotReadyBlocksWithoutStarting() {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.of(), constant("BUY"), false, tracker);

        var m = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals("blocked", m.getString("state"));
        assertTrue(tracker.markets().isEmpty(), "LLM 未配置时不得登记批次");
    }

    @Test
    void batchStatusReportsProgressAndLastResults() {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.of(), constant("BUY"), true, tracker);
        a.start("CN", "light", false);
        waitDone(tracker, "CN");

        ToolDef status = tool(a, "get_batch_status");
        String out = assertDoesNotThrow(() -> status.execute(JsonUtils.parseObject("{}")));
        var m = JsonUtils.parseObject(out);

        assertEquals(false, m.getBoolean("running"));
        assertEquals(3, m.getInt("done").intValue());
        assertEquals(3, m.getInt("total").intValue());
        assertEquals(0, m.getInt("errors").intValue());
        assertEquals(0, m.getInt("skippedToday").intValue());
        assertEquals("light", m.getString("mode"));
        assertNotNull(m.get("startedAt"));
        assertNotNull(m.get("updatedAt"));
        var results = m.getArray("lastResults");
        assertEquals(3, results.size(), "最近结果最多 10 条，这里 3 只都应命中");
        assertNotNull(results.getObject(0).getString("code"));
        assertNotNull(results.getObject(0).getString("decision"));
    }

    @Test
    void skipsTodayDiagnosedRegardlessOfStyle() {
        // 实测回归：600519 今日的正式诊断落的是 momentum 风格，账户风格是 value。
        // 跳过判定必须按"今日已诊"（任意风格），否则整批重跑 = 白花钱。
        var tracker = new BatchAnalyzeTracker();
        var seenStyles = new java.util.ArrayList<String>();
        BatchAnalyzeAbility.Runner capture = (code, style, mode) -> {
            seenStyles.add(style);
            return new BatchAnalyzeAbility.Result("BUY", 70);
        };
        var a = ability(WATCHLIST, Set.of("600519"), capture, true, tracker);

        var m = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals(1, m.getInt("skippedToday").intValue());
        assertEquals(3, m.getInt("total").intValue());
        assertEquals(2, m.getInt("wouldRunCount").intValue());
        waitDone(tracker, "CN");
        assertFalse(seenStyles.contains(null));
        assertEquals(List.of(ACCOUNT_STYLE, ACCOUNT_STYLE), seenStyles,
            "执行风格取账户风格（与 /api/analysis/batch 一致）");
    }

    @Test
    void accountStyleOverridesGraphDefault() {
        var tracker = new BatchAnalyzeTracker();
        var seen = new java.util.ArrayList<String>();
        var a = ability(WATCHLIST, Set.of(), (code, style, mode) -> {
            seen.add(style);
            return new BatchAnalyzeAbility.Result("BUY", 70);
        }, true, tracker, "momentum");

        a.start("CN", "light", false);
        waitDone(tracker, "CN");
        assertEquals(List.of("momentum", "momentum", "momentum"), seen);
    }

    @Test
    void wouldRunIsTruncatedExplicitlyAndCountsAddUp() {
        var many = new java.util.ArrayList<String>();
        for (int i = 0; i < 25; i++) many.add(String.format("%06d", 600000 + i));
        var tracker = new BatchAnalyzeTracker();
        var a = BatchAnalyzeAbility.withDeps(
            id -> many,
            (code, mode) -> "600000".equals(code),   // 1 只今日已诊
            (code, style, mode) -> new BatchAnalyzeAbility.Result("BUY", 70),
            () -> true, id -> "value", tracker);
        System.setProperty(BatchAnalyzeAbility.DRY_RUN_PROP, "true");
        try {
            var m = JsonUtils.parseObject(a.start("CN", "light", false));
            assertEquals(25, m.getInt("total").intValue());
            assertEquals(1, m.getInt("skippedToday").intValue());
            assertEquals(24, m.getInt("wouldRunCount").intValue());
            assertEquals(25, m.getInt("skippedToday").intValue()
                + m.getInt("wouldRunCount").intValue(), "total = 跳过 + 待跑");
            assertEquals(BatchAnalyzeAbility.MAX_WOULD_RUN, m.getArray("wouldRun").size(),
                "列表截断到上限");
            assertEquals(true, m.getBoolean("truncated"), "截断必须显式标记");
        } finally {
            System.clearProperty(BatchAnalyzeAbility.DRY_RUN_PROP);
        }
    }

    @Test
    void dryRunCountsWithoutStartingAnyDiagnosis() {
        var tracker = new BatchAnalyzeTracker();
        var calls = new AtomicInteger();
        var a = ability(WATCHLIST, Set.of("600519"),
            (code, style, mode) -> { calls.incrementAndGet(); return new BatchAnalyzeAbility.Result("BUY", 70); },
            true, tracker);
        System.setProperty(BatchAnalyzeAbility.DRY_RUN_PROP, "true");
        try {
            var m = JsonUtils.parseObject(a.start("CN", "light", false));
            assertEquals("dryRun", m.getString("state"));
            assertEquals(1, m.getInt("skippedToday").intValue());
            assertEquals(3, m.getInt("total").intValue());
            assertEquals(2, m.getInt("wouldRunCount").intValue());
            assertEquals(3, m.getInt("skippedToday").intValue()
                + m.getInt("wouldRunCount").intValue(), "total = 跳过 + 待跑");
            assertEquals("value", m.getString("accountStyle"));
            assertEquals(2, m.getArray("wouldRun").size());
            assertEquals(false, m.getBoolean("truncated"));
            assertTrue(tracker.markets().isEmpty(), "dryRun 不得登记/发起批次");
            assertEquals(0, calls.get(), "dryRun 不得调用任何诊断");
        } finally {
            System.clearProperty(BatchAnalyzeAbility.DRY_RUN_PROP);
        }
    }

    @Test
    void quickModeIsPassedThroughVerbatimNotNormalizedToFull() throws Exception {
        // 回归：PipelineContract.normalizeMode 只认 light，其余一律归 full——quick 会被
        // 静默升级到最贵的 DAG。批量必须把 quick 原样传给 DiagnosisRunService（PM loop）。
        var tracker = new BatchAnalyzeTracker();
        var seenModes = new java.util.ArrayList<String>();
        var a = ability(WATCHLIST, Set.of(), (code, style, mode) -> {
            seenModes.add(mode);
            return new BatchAnalyzeAbility.Result("BUY", 70);
        }, true, tracker);

        var m = JsonUtils.parseObject(tool(a, "batch_analyze")
            .execute(JsonUtils.parseObject("{\"mode\":\"quick\"}")));
        assertEquals("quick", m.getString("mode"), "返回里必须是 quick，而不是 full");
        assertEquals("quick", m.getString("skipScope"), "quick 批次的跳过口径是 pm-loop 条目");
        waitDone(tracker, "CN");
        assertEquals(List.of("quick", "quick", "quick"), seenModes,
            "传给 run service 的 mode 必须是 quick");
    }

    @Test
    void invalidModeIsRejectedExplicitly() throws Exception {
        var tracker = new BatchAnalyzeTracker();
        var calls = new AtomicInteger();
        var a = ability(WATCHLIST, Set.of(),
            (code, style, mode) -> { calls.incrementAndGet(); return new BatchAnalyzeAbility.Result("BUY", 70); },
            true, tracker);

        var m = JsonUtils.parseObject(tool(a, "batch_analyze")
            .execute(JsonUtils.parseObject("{\"mode\":\"turbo\"}")));
        assertEquals("error", m.getString("state"));
        String reason = m.getString("reason");
        assertTrue(reason.contains("quick|light|full"), "必须列出可选值: " + reason);
        assertTrue(reason.contains("turbo"), reason);
        assertTrue(tracker.markets().isEmpty(), "非法模式不得登记批次");
        assertEquals(0, calls.get());
    }

    @Test
    void lightAndFullReportFormalSkipScope() {
        for (String mode : List.of("light", "full")) {
            var tracker = new BatchAnalyzeTracker();
            var a = ability(WATCHLIST, Set.of(), constant("BUY"), true, tracker);
            var m = JsonUtils.parseObject(a.start("CN", mode, false));
            assertEquals(mode, m.getString("mode"));
            assertEquals("formal", m.getString("skipScope"));
            waitDone(tracker, "CN");
        }
    }

    @Test
    void quickSkipLooksAtQuickEntriesOnly() {
        // quick 批次的跳过判定看"今日已有 pm-loop 条目"，formal 口径下同一只不算已诊
        var tracker = new BatchAnalyzeTracker();
        BatchAnalyzeAbility quickScoped = BatchAnalyzeAbility.withDeps(
            id -> WATCHLIST,
            (code, mode) -> "quick".equals(mode) && "600519".equals(code),
            (code, style, mode) -> new BatchAnalyzeAbility.Result("BUY", 70),
            () -> true, id -> "value", tracker);

        var quick = JsonUtils.parseObject(quickScoped.start("CN", "quick", false));
        assertEquals(1, quick.getInt("skippedToday").intValue(), "quick 口径命中 pm-loop 条目");
        assertEquals("quick", quick.getString("skipScope"));
        waitDone(tracker, "CN");

        var other = new BatchAnalyzeTracker();
        BatchAnalyzeAbility lightScoped = BatchAnalyzeAbility.withDeps(
            id -> WATCHLIST,
            (code, mode) -> "quick".equals(mode) && "600519".equals(code),
            (code, style, mode) -> new BatchAnalyzeAbility.Result("BUY", 70),
            () -> true, id -> "value", other);
        var light = JsonUtils.parseObject(lightScoped.start("CN", "light", false));
        assertEquals(0, light.getInt("skippedToday").intValue(), "formal 口径下不跳过");
        assertEquals("formal", light.getString("skipScope"));
        waitDone(other, "CN");
    }

    @Test
    void toolDefaultsToLightMode() throws Exception {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.copyOf(WATCHLIST), constant("BUY"), true, tracker);
        // 走工具面（不传 mode）——normalizeMode(null) 会归到 full，工具缺省必须是 light
        var m = JsonUtils.parseObject(tool(a, "batch_analyze")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("light", m.getString("mode"));
        assertEquals("formal", m.getString("skipScope"));
    }

    @Test
    void statusWithoutAnyBatchSaysSo() throws Exception {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.of(), constant("BUY"), true, tracker);
        var m = JsonUtils.parseObject(tool(a, "get_batch_status")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals(false, m.getBoolean("running"));
        assertTrue(m.getString("hint").contains("batch_analyze"));
    }

    @Test
    void autoAllowCoversBatchButNotUnrelatedWrites() {
        var a = ability(WATCHLIST, Set.of(), constant("BUY"), true, new BatchAnalyzeTracker());
        assertTrue(a.autoAllow("batch_analyze", false), "批量分析免审批（与 run_diagnosis 同策略）");
        assertTrue(a.autoAllowHeavy("batch_analyze", false), "批量诊断的 HEAVY 只限并发，不变成审批");
        assertFalse(a.autoAllow("some_write_tool", false), "其它写工具不得顺手放行");
        assertTrue(a.autoAllow("get_batch_status", true));
    }

    // ── helpers ────────────────────────────────────────────

    private static void waitDone(BatchAnalyzeTracker tracker, String market) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (tracker.running(market) && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        assertFalse(tracker.running(market), "批次应在 5s 内结束");
    }

    /** 工具面取用（ability.tools 里按名字找）。 */
    private static ToolDef tool(BatchAnalyzeAbility a, String name) {
        return a.tools(com.jujin.harness.agent.ability.Ability.Bindings.NONE).stream()
            .filter(t -> name.equals(t.name()))
            .findFirst().orElseThrow();
    }
}
