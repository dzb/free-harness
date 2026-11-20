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

    private static BatchAnalyzeAbility ability(List<String> watchlist, Set<String> todayDone,
                                               BatchAnalyzeAbility.Runner runner,
                                               boolean llmReady, BatchAnalyzeTracker tracker) {
        return BatchAnalyzeAbility.withDeps(
            id -> watchlist,
            (code, style) -> todayDone.contains(code),
            runner, () -> llmReady, tracker);
    }

    private static BatchAnalyzeAbility.Runner constant(String decision) {
        return (code, mode) -> new BatchAnalyzeAbility.Result(decision, 70);
    }

    @Test
    void returnsRunningImmediatelyAndCountsSkippedToday() throws Exception {
        var tracker = new BatchAnalyzeTracker();
        var gate = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        BatchAnalyzeAbility.Runner blocking = (code, mode) -> {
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
        assertEquals(2, m.getInt("total").intValue(), "total 只算真正要跑的");
        assertEquals("light", m.getString("mode"));
        assertTrue(elapsed < 3_000, "必须立即返回（实际 " + elapsed + "ms）");
        assertTrue(started.await(3, TimeUnit.SECONDS), "后台线程应已开始跑");

        // 防重入：同市场已有批次 → 返回进行中，不再发起
        var again = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals("running", again.getString("state"));
        assertTrue(again.getString("hint").contains("已有批量分析在跑"), again.getString("hint"));
        assertEquals(2, again.getInt("total").intValue(), "不得覆盖原批次");

        gate.countDown();
        waitDone(tracker, "CN");
    }

    @Test
    void forceRerunsTodayDoneStocks() {
        var tracker = new BatchAnalyzeTracker();
        var asked = new AtomicInteger();
        var a = ability(WATCHLIST, Set.of("600519", "000001"),
            (code, mode) -> { asked.incrementAndGet(); return new BatchAnalyzeAbility.Result("HOLD", 50); },
            true, tracker);

        var m = JsonUtils.parseObject(a.start("CN", "full", true));
        assertEquals(0, m.getInt("skippedToday").intValue(), "force=true 不跳过");
        assertEquals(3, m.getInt("total").intValue());
        waitDone(tracker, "CN");
        assertEquals(3, asked.get());
    }

    @Test
    void allSkippedFinishesAsDone() {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.copyOf(WATCHLIST), constant("BUY"), true, tracker);

        var m = JsonUtils.parseObject(a.start("CN", "light", false));
        assertEquals("done", m.getString("state"));
        assertEquals(0, m.getInt("total").intValue());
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
    void toolDefaultsToLightMode() throws Exception {
        var tracker = new BatchAnalyzeTracker();
        var a = ability(WATCHLIST, Set.copyOf(WATCHLIST), constant("BUY"), true, tracker);
        // 走工具面（不传 mode）——normalizeMode(null) 会归到 full，工具缺省必须是 light
        var m = JsonUtils.parseObject(tool(a, "batch_analyze")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("light", m.getString("mode"));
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
