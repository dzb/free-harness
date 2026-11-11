package com.jujin.harness.agent.runner;

import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.ToolLoopGuard;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** ReviewGate 裁定规则矩阵 — 误报豁免 / 确认纠正 / 连续确认弃子目标 / 误报熔断。 */
class ReviewGateTest {

    private static final AgentSpec SPEC = AgentSpec.of("ag", "Agent", List.of());

    private static ToolLoopGuard.Call call(String tool, String input) {
        return new ToolLoopGuard.Call(tool, input, "out", 1_000L, false, null);
    }

    private static ToolLoopGuard.Verdict suspected(String tool, int count) {
        // Verdict.suspected 工厂是包私有（tool 包内），测试用 public record 构造器
        return new ToolLoopGuard.Verdict(ToolLoopGuard.Kind.SUSPECTED, "滑窗内仅 1 种调用", tool, count);
    }

    @Test
    void okProceedsWithoutInstruction() {
        var gate = new ReviewGate((v, e, s) -> { fail("OK 不应触发复核"); return null; });
        var r = gate.judge(ToolLoopGuard.Verdict.OK, List.of(), SPEC);
        assertEquals(ReviewGate.Outcome.PROCEED, r.outcome());
        assertNull(r.instruction());
    }

    @Test
    void falsePositiveProceedsSilently() {
        var gate = new ReviewGate((v, e, s) -> ReviewPolicy.Review.fp());
        var r = gate.judge(suspected("grep", 5), List.of(call("grep", "a")), SPEC);
        assertEquals(ReviewGate.Outcome.PROCEED, r.outcome());
        assertNull(r.instruction());
    }

    @Test
    void policyStopsBeingConsultedAfterThreeFalsePositives() {
        var calls = new AtomicInteger();
        var gate = new ReviewGate((v, e, s) -> {
            calls.incrementAndGet();
            return ReviewPolicy.Review.fp();
        });
        for (int i = 0; i < 10; i++)
            gate.judge(suspected("grep", 5), List.of(call("grep", "a")), SPEC);
        assertEquals(3, calls.get(), "同一工具累计 3 次误报后策略不再被咨询");
    }

    @Test
    void confirmInjectsCorrection() {
        var gate = new ReviewGate((v, e, s) -> ReviewPolicy.Review.confirm("改用 deepen_data"));
        var r = gate.judge(suspected("web_search", 5), List.of(call("web_search", "a")), SPEC);
        assertEquals(ReviewGate.Outcome.CORRECT, r.outcome());
        assertEquals("改用 deepen_data", r.instruction());
    }

    @Test
    void twoConsecutiveConfirmsGiveUpSubgoal() {
        var gate = new ReviewGate((v, e, s) -> ReviewPolicy.Review.confirm("放弃该路径"));
        assertEquals(ReviewGate.Outcome.CORRECT,
            gate.judge(suspected("web_search", 5), List.of(), SPEC).outcome());
        var second = gate.judge(suspected("web_search", 6), List.of(), SPEC);
        assertEquals(ReviewGate.Outcome.GIVE_UP_SUBGOAL, second.outcome());
        assertEquals("放弃该路径", second.instruction());
    }

    @Test
    void confirmStreakResetsOnOtherTool() {
        var gate = new ReviewGate((v, e, s) -> ReviewPolicy.Review.confirm("纠正"));
        gate.judge(suspected("web_search", 5), List.of(), SPEC);
        // 换工具 → streak 清零，仍 CORRECT 而非 GIVE_UP
        assertEquals(ReviewGate.Outcome.CORRECT,
            gate.judge(suspected("grep", 5), List.of(), SPEC).outcome());
        assertEquals(ReviewGate.Outcome.CORRECT,
            gate.judge(suspected("web_search", 5), List.of(), SPEC).outcome());
    }

    @Test
    void giveUpFlagWinsImmediately() {
        var gate = new ReviewGate((v, e, s) -> ReviewPolicy.Review.giveUp("证据表明无进展"));
        var r = gate.judge(suspected("web_search", 5), List.of(), SPEC);
        assertEquals(ReviewGate.Outcome.GIVE_UP_SUBGOAL, r.outcome());
    }

    @Test
    void falsePositiveStreakResetsConfirmCount() {
        var gate = new ReviewGate((v, e, s) ->
            v.count() > 5 ? ReviewPolicy.Review.fp() : ReviewPolicy.Review.confirm("纠正"));
        gate.judge(suspected("grep", 5), List.of(), SPEC);        // confirm streak=1
        gate.judge(suspected("grep", 9), List.of(), SPEC);        // fp → streak 清零
        assertEquals(ReviewGate.Outcome.CORRECT,
            gate.judge(suspected("grep", 5), List.of(), SPEC).outcome());
    }

    @Test
    void resetClearsAllCounters() {
        var calls = new AtomicInteger();
        var gate = new ReviewGate((v, e, s) -> { calls.incrementAndGet(); return ReviewPolicy.Review.fp(); });
        for (int i = 0; i < 3; i++) gate.judge(suspected("grep", 5), List.of(), SPEC);
        gate.reset();
        gate.judge(suspected("grep", 5), List.of(), SPEC);
        assertEquals(4, calls.get(), "reset 后策略重新被咨询");
    }
}
