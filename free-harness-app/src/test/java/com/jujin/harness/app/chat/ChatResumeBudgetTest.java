package com.jujin.harness.app.chat;

import com.jujin.harness.agent.runner.AgentRunner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 审批续跑不能重置 chat 的轮次/墙钟预算（旧快照 0 值保持向后兼容）。 */
class ChatResumeBudgetTest {

    private static AgentRunner.Suspended suspended(int turn, long elapsedMs) {
        return AgentRunner.Suspended.restore(List.of(), List.of(), List.of(), "",
            List.of(), List.of(), false, turn, elapsedMs);
    }

    @Test
    void remainingTurnsAndDeadlineContinueFromSuspension() {
        var budget = ChatAgent.resumeBudget(suspended(3, 60_000));
        assertEquals(ChatAgent.CHAT_MAX_TURNS - 3, budget.maxTurns());
        assertEquals(ChatAgent.CHAT_DEADLINE_MS - 60_000, budget.deadlineMs());
    }

    @Test
    void oldSnapshotGetsFullBudgetAndOverrunGetsMinimum() {
        var old = ChatAgent.resumeBudget(suspended(0, 0));
        assertEquals(ChatAgent.CHAT_MAX_TURNS, old.maxTurns());
        assertEquals(ChatAgent.CHAT_DEADLINE_MS, old.deadlineMs());

        var over = ChatAgent.resumeBudget(suspended(99, ChatAgent.CHAT_DEADLINE_MS + 1));
        assertEquals(1, over.maxTurns(), "至少留一轮收尾");
        assertEquals(ChatAgent.CHAT_RESUME_MIN_DEADLINE_MS, over.deadlineMs(),
            "已超时也要给最终收尾一个可用的最小窗口");
    }

    @Test
    void chainedSuspensionsAccumulateInsteadOfResetting() {
        var first = suspended(2, 60_000);
        var second = suspended(3, 30_000);
        var accumulated = ChatAgent.accumulateSuspension(first, second);
        assertEquals(5, accumulated.turn);
        assertEquals(90_000L, accumulated.elapsedMs);
    }
}
