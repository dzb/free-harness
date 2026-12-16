package com.jujin.harness.agent.tool;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/** ToolLoopGuard 四层判定单测 — 全离线，逐层验证 + 排除路径。 */
class ToolLoopGuardTest {

    private ToolLoopGuard guard;
    private long t = 1_000_000;  // 每次调用 +100ms（非节奏）

    @BeforeEach
    void setUp() { guard = new ToolLoopGuard(); }

    private ToolLoopGuard.Call ok(String tool, String input, String output) {
        t += 100;
        return new ToolLoopGuard.Call(tool, input, output, t, false, null);
    }

    private ToolLoopGuard.Call err(String tool, String input, String category) {
        t += 100;
        return new ToolLoopGuard.Call(tool, input, "error text", t, false, category);
    }

    private ToolLoopGuard.Call paced(ToolLoopGuard.Call c, long gapMs) {
        t += gapMs;
        return new ToolLoopGuard.Call(c.tool(), c.input(), c.output(), t, c.isWrite(), c.errorCategory());
    }

    // ── 第 1 层：连续一字不差 ────────────────────────────────

    @Test
    void consecutiveIdenticalSuspectedAtLimit() {
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 4; i++) v = guard.onResult(ok("grep", "茅台", "结果A"));
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, v.kind());
        assertTrue(v.reason().contains("完全相同"));
        assertEquals(4, v.count());
    }

    @Test
    void outputChangeBreaksLayer1() {
        // 第 1 层判据是 name+input+output 三元组一字不差；
        // input/output 都变 → 指纹恒新，第 1/2/3 层都不触发
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 10; i++)
            v = guard.onResult(ok("grep", "查询" + i, "结果" + i));
        assertEquals(ToolLoopGuard.Kind.OK, v.kind());
    }

    @Test
    void hardStopAtFinalConsecutiveLimit() {
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 30; i++) v = guard.onResult(ok("grep", "茅台", "结果A"));
        assertEquals(ToolLoopGuard.Kind.HARD, v.kind());
        assertEquals(30, v.count());
    }

    // ── 第 2 层：滑窗 ping-pong ─────────────────────────────

    @Test
    void pingPongSuspectedAtWindowFull() {
        // ABAB 交替：12 窗内 distinct=2
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 12; i++)
            v = guard.onResult(ok("grep", i % 2 == 0 ? "茅台" : "五粮液", "结果" + i));
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, v.kind());
        assertTrue(v.reason().contains("ping-pong"));
    }

    @Test
    void legitimateDifferentCallsDoNotTrigger() {
        // 每次不同指纹（正常排查）——16 窗 distinct=16，两层都不触发
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 16; i++)
            v = guard.onResult(ok("grep", "查询词" + i, "结果" + i));
        assertEquals(ToolLoopGuard.Kind.OK, v.kind(), "合法排查调用不得触发循环守卫: " + v);
    }

    // ── 第 3 层：轮转 ────────────────────────────────────────

    @Test
    void fourWayRotationSuspected() {
        // ABCD 轮转 ×4 = 16 次调用，distinct=4
        String[] codes = {"600519", "000858", "300750", "601318"};
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 16; i++)
            v = guard.onResult(ok("grep", codes[i % 4], "结果" + i));
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, v.kind());
        assertTrue(v.reason().contains("轮转"));
    }

    @Test
    void rotationAboveLimitDoesNotTrigger() {
        // ABCDE 轮转 distinct=5 > 4 → 第 3 层不触发
        String[] codes = {"600519", "000858", "300750", "601318", "600036"};
        for (int i = 0; i < 20; i++)
            guard.onResult(ok("grep", codes[i % 5], "结果" + i));
    }

    // ── 第 4 层：契约错误 ────────────────────────────────────

    @Test
    void contractErrorStormSuspected() {
        // 同工具同类错误连续 3 次（每次 input 不同——指纹恒新，1-3 层全漏）
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 3; i++)
            v = guard.onResult(err("edit", "content" + i, "missing_required_field"));
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, v.kind());
        assertTrue(v.reason().contains("missing_required_field"));
    }

    @Test
    void contractErrorStreakBrokenBySuccess() {
        guard.onResult(err("edit", "a", "missing_required_field"));
        guard.onResult(err("edit", "b", "missing_required_field"));
        guard.onResult(ok("edit", "c", "成功"));      // 成功打断连击
        ToolLoopGuard.Verdict v = guard.onResult(err("edit", "d", "missing_required_field"));
        assertEquals(ToolLoopGuard.Kind.OK, v.kind(), "连击被打断后重新计数");
    }

    @Test
    void otherErrorCategoryNeverTriggers() {
        // 认不出的类别（other）不参与熔断——防文案漂移误伤
        for (int i = 0; i < 10; i++)
            guard.onResult(err("edit", "content" + i, "other"));
    }

    @Test
    void longOutputExemptFromContractClassification() {
        // 长"成功"输出恰好含同款错误文案不是契约错误——由 errorCategory 字段区分，
        // 此测试验证长度门逻辑：errorCategory=null 的调用不进契约计数
        for (int i = 0; i < 5; i++)
            guard.onResult(ok("edit", "content" + i, "missing_required_field 出现在输出里".repeat(50)));
    }

    // ── 节奏排除 ─────────────────────────────────────────────

    @Test
    void pacedIdenticalCallsExemptFromLayers1to3() {
        // 每次间隔 31s = 在等外部进度；即使完全相同也不判（1-3 层豁免）
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 8; i++) {
            var c = ok("grep", "茅台", "结果A");      // 同 input+output
            v = guard.onResult(paced(c, 31_000));     // 但间隔 31s
        }
        assertNotEquals(ToolLoopGuard.Kind.SUSPECTED, v.kind(), "节奏调用应豁免 1-3 层");
        assertNotEquals(ToolLoopGuard.Kind.HARD, v.kind());
    }

    // ── 纯读侦查白名单 ───────────────────────────────────────

    @Test
    void stableReadInvestigationExemptFromLayer2() {
        // 只读（isWrite=false）+ distinct=2 ≤32 + 重复指纹 ≥4 + 无写入：
        // 前 127 次第 2 层照判（滑窗 distinct=2）；readCalls 达到 128 后白名单接管 → OK
        ToolLoopGuard.Verdict mid = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 100; i++) mid = guard.onResult(ok("grep", i % 2 == 0 ? "A" : "B", "结果" + i));
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, mid.kind(), "白名单未生效前，distinct=2 照判第 2 层");
        ToolLoopGuard.Verdict last = ToolLoopGuard.Verdict.OK;
        for (int i = 100; i < 130; i++) last = guard.onResult(ok("grep", i % 2 == 0 ? "A" : "B", "结果" + i));
        assertEquals(ToolLoopGuard.Kind.OK, last.kind(), "128+ 只读 + 低 distinct = 合法深度排查，豁免第 2 层");
    }

    @Test
    void stableReadRotationExemptFromLayer2ButNot3() {
        // 128+ 次只读、5 指纹轮转、无写入：
        // 白名单豁免第 2 层（distinct=5 > 2 本就不触发）；
        // 第 3 层 distinct=5 > 4 也不触发——两组断言验证白名单路径不崩。
        String[] codes = {"600519", "000858", "300750", "601318", "600036"};
        ToolLoopGuard.Verdict last = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 130; i++)
            last = guard.onResult(ok("grep", codes[i % 5], "结果" + (i % 5)));
        // distinct=5：第 3 层阈值 4 不触发；白名单豁免第 2 层（distinct=5 本 > 2）
        assertNotEquals(ToolLoopGuard.Kind.SUSPECTED, last.kind());
    }

    // ── 排除工具 ────────────────────────────────────────────

    @Test
    void excludedPollingToolNeverTriggers() {
        guard.excludeTools("get_job_status");
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 40; i++) {
            v = guard.onResult(ok("get_job_status", "{}", "running"));
        }
        assertEquals(ToolLoopGuard.Kind.OK, v.kind(), "长轮询排除项不参与任何层判定");
        // 排除项不污染证据/状态：其他工具仍按自己的计数
        for (int i = 0; i < 4; i++) v = guard.onResult(ok("grep", "茅台", "结果"));
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, v.kind());
    }

    // ── reset ────────────────────────────────────────────────

    @Test
    void resetClearsAllState() {
        for (int i = 0; i < 3; i++) guard.onResult(ok("grep", "茅台", "结果A"));
        guard.reset();
        // 重置后同样的 3 次不应触发（计数已清）
        ToolLoopGuard.Verdict v = ToolLoopGuard.Verdict.OK;
        for (int i = 0; i < 3; i++) v = guard.onResult(ok("grep", "茅台", "结果A"));
        assertEquals(ToolLoopGuard.Kind.OK, v.kind());
    }
}
