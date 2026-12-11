package com.jujin.harness.app.chat;

import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 续跑入口编排：归属/忙/审批卡/降级/引擎回调与收尾。 */
class ChatResumeCoordinatorTest {

    private static final Map<String, Object> RUN = Map.of("market", "CN", "account", "acc-1");

    private ChatHitlStore hitl;
    private ChatApprovalService approvals;
    private ChatRunCoordinator runs;
    private ChatSessionStore sessions;
    private String sid;
    private ChatResumeCoordinator coordinator;
    private final AtomicInteger cardCalls = new AtomicInteger();
    private final AtomicInteger engineCalls = new AtomicInteger();
    private final AtomicInteger afterCompletion = new AtomicInteger();
    private final List<String> remembered = new ArrayList<>();
    private final AtomicReference<ChatHitlStore.Pending> enginePending = new AtomicReference<>();
    private volatile RuntimeException engineFailure;

    private void setup(Path dir) {
        hitl = new ChatHitlStore((Path) null);
        approvals = new ChatApprovalService(hitl,
            new ApprovalAudit(dir.resolve("audit").resolve("approvals.jsonl")));
        runs = new ChatRunCoordinator();
        sessions = new ChatSessionStore(false);
        sid = sessions.createSession("u1", "default");
        coordinator = new ChatResumeCoordinator(approvals, new ChatJournalService(dir), runs,
            sessions, "local",
            pending -> {
                cardCalls.incrementAndGet();
                return ChatAgent.ChatResponse.text("cards:" + pending.undecided().size());
            },
            (session, response) -> remembered.add(response.text()),
            session -> afterCompletion.incrementAndGet(),
            (pending, decision, listener) -> {
                engineCalls.incrementAndGet();
                enginePending.set(pending);
                if (engineFailure != null) throw engineFailure;
                return ChatAgent.ChatResponse.text("engine-ok");
            });
    }

    private static AgentRunner.Suspended suspended(String... callIds) {
        var calls = new ArrayList<ApprovalRequest>();
        for (String id : callIds) {
            calls.add(new ApprovalRequest(id, "backfill_data", "{}", "r", false, false));
        }
        return AgentRunner.Suspended.restore(List.of(), List.of(), calls, "",
            List.of(), List.of(), false);
    }

    private ChatAgent.ChatResponse resume(String callId, ApprovalDecision decision) {
        return coordinator.resume(callId, decision, sid, null);
    }

    @Test
    void unknownOrCrossSessionReturnsNull(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");
        var approve = ApprovalDecision.parse("approve");

        assertNull(coordinator.resume("missing", approve, sid, null));
        assertNull(coordinator.resume("c1", approve, "other-session", null));
        assertEquals(0, engineCalls.get());
        assertEquals(0, afterCompletion.get());
    }

    @Test
    void busySessionReturnsBusyWithoutEngineOrCompletion(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");
        var held = runs.tryAcquire(sid);   // 模拟另一条 run 正在处理
        try {
            var response = resume("c1", ApprovalDecision.parse("approve"));

            assertTrue(response instanceof ChatAgent.ChatResponse.BusyResponse);
            var busy = (ChatAgent.ChatResponse.BusyResponse) response;
            assertEquals(1, busy.pendingHitl());
            assertEquals("会话正在处理另一条消息，请稍候再审批。", busy.text());
            assertEquals(0, engineCalls.get());
            assertEquals(0, afterCompletion.get(), "忙时未进入收尾流程");
        } finally {
            if (held != null) held.close();
        }
    }

    @Test
    void completeDecisionCallsEngineAndCompletesRun(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");

        var response = resume("c1", ApprovalDecision.parse("approve"));

        assertEquals("engine-ok", response.text());
        assertEquals(1, engineCalls.get());
        assertTrue(enginePending.get().complete());
        assertTrue(enginePending.get().decisions().containsKey("c1"));
        assertEquals(1, afterCompletion.get());
        assertNull(runs.active(sid), "运行占位必须释放");
        assertNull(runs.current());
        assertTrue(approvals.pending(sid).isEmpty(), "批次已消费");
    }

    @Test
    void partialDecisionReturnsCardsAndReleasesRun(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1", "c2"), RUN, "u1", "acc-1");

        var partial = resume("c1", ApprovalDecision.parse("approve"));

        assertEquals("cards:1", partial.text());
        assertEquals(1, cardCalls.get());
        assertEquals(0, engineCalls.get(), "未齐备不续跑");
        assertEquals(1, afterCompletion.get(), "每次请求都收尾并唤醒队列");
        assertNull(runs.active(sid));
        assertEquals(1, approvals.pendingCards(sid));

        var complete = resume("c2", ApprovalDecision.parse("reject"));
        assertEquals("engine-ok", complete.text());
        assertEquals(1, engineCalls.get());
        assertEquals(2, afterCompletion.get());
    }

    @Test
    void duplicateDecisionShowsCardsWithoutReaudit(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1", "c2"), RUN, "u1", "acc-1");
        var approve = ApprovalDecision.parse("approve");

        assertEquals("cards:1", resume("c1", approve).text());
        assertEquals("cards:1", resume("c1", approve).text(), "重复提交仍返回卡");

        assertEquals(2, cardCalls.get());
        assertEquals(0, engineCalls.get());
        assertEquals(2, afterCompletion.get(), "两次请求各自收尾");
    }

    @Test
    void degradedBatchRemembersAndSkipsEngine(@TempDir Path dir) {
        setup(dir);
        hitl.put(new ChatHitlStore.Pending(sid, "b-degraded",
            List.of(new ChatHitlStore.Call("c1", "backfill_data", "{\"x\":1}", "r", false, false)),
            Map.of(), null, null, Instant.now().toString()));

        var response = resume("c1", ApprovalDecision.parse("approve"));

        assertTrue(response.text().contains("审批单因服务重启丢失了执行上下文"));
        assertEquals(1, remembered.size());
        assertEquals(response.text(), remembered.get(0));
        assertEquals(0, engineCalls.get(), "降级态不进入引擎");
        assertEquals(1, afterCompletion.get());
        assertTrue(approvals.pending(sid).isEmpty());
    }

    @Test
    void engineFailureStillReleasesRunAndCompletes(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");
        engineFailure = new IllegalStateException("engine boom");

        assertThrows(IllegalStateException.class, () -> resume("c1", ApprovalDecision.parse("approve")));

        assertEquals(1, afterCompletion.get(), "引擎异常仍执行 finally");
        assertNull(runs.active(sid));
        assertNull(runs.current());
    }

    @Test
    void blankSessionIdIsRejected(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");
        assertNull(coordinator.resume("c1", ApprovalDecision.parse("approve"), null, null));
        assertFalse(engineCalls.get() > 0);
        assertNotNull(approvals.get("c1"));
    }
}
