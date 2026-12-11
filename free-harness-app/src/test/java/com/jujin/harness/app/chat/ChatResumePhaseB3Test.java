package com.jujin.harness.app.chat;

import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.LlmUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B3c 补充契约（开发者 ChatResumeCoordinatorTest 之外的边界）：
 * 不存在/跨会话/忙不产生 journal；partial 也开闭 journal；engine 只 complete 调一次且
 * listener 经 journal 包裹；persisted=false abandon；异常/降级/duplicate 的收尾与审计。
 */
class ChatResumePhaseB3Test {

    private static final Map<String, Object> RUN = Map.of("market", "CN", "account", "acc-1");

    private Path dir;
    private ChatHitlStore hitl;
    private ChatApprovalService approvals;
    private ChatJournalService journals;
    private ChatRunCoordinator runs;
    private ChatSessionStore sessions;
    private String sid;
    private ChatResumeCoordinator coordinator;

    private final AtomicInteger engineCalls = new AtomicInteger();
    private final AtomicInteger cardCalls = new AtomicInteger();
    private final AtomicInteger afterCompletion = new AtomicInteger();
    private final List<String> remembered = new ArrayList<>();
    private final AtomicReference<ChatAgent.ChatListener> engineListener = new AtomicReference<>();
    private volatile ConsumerHolder engineBehavior = new ConsumerHolder();
    private volatile RuntimeException engineFailure;
    private volatile ChatAgent.ChatResponse engineResult = ChatAgent.ChatResponse.text("engine-ok");
    private volatile AtomicReference<Boolean> runReleasedAtCompletion = new AtomicReference<>();

    /** 可变 engine 行为（listener 探针）。 */
    private static class ConsumerHolder {
        void accept(ChatAgent.ChatListener listener) { }
    }

    private void setup(Path dir) {
        this.dir = dir;
        this.hitl = new ChatHitlStore((Path) null);
        this.approvals = new ChatApprovalService(hitl,
            new ApprovalAudit(dir.resolve("audit").resolve("approvals.jsonl")));
        this.journals = new ChatJournalService(dir);
        this.runs = new ChatRunCoordinator();
        this.sessions = new ChatSessionStore(false);
        this.sid = sessions.createSession("u1", "default");
        this.coordinator = new ChatResumeCoordinator(approvals, journals, runs, sessions, "local",
            pending -> {
                cardCalls.incrementAndGet();
                return ChatAgent.ChatResponse.text("cards:" + pending.undecided().size());
            },
            (session, response) -> remembered.add(response.text()),
            session -> {
                afterCompletion.incrementAndGet();
                runReleasedAtCompletion.set(runs.active(sid) == null && runs.current() == null);
            },
            (pending, decision, listener) -> {
                engineCalls.incrementAndGet();
                engineListener.set(listener);
                engineBehavior.accept(listener);
                if (engineFailure != null) throw engineFailure;
                return engineResult;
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

    private List<Path> journalFiles() throws Exception {
        Path runDir = dir.resolve("runs").resolve(sid);
        if (!Files.isDirectory(runDir)) return List.of();
        try (var files = Files.list(runDir)) {
            return files.filter(p -> p.toString().endsWith(".jsonl")).sorted().toList();
        }
    }

    private static String lastLine(Path file) throws Exception {
        var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        return lines.isEmpty() ? "" : lines.get(lines.size() - 1);
    }

    @Test
    void missingCrossSessionAndBusyLeaveNoJournal(@TempDir Path dir) throws Exception {
        setup(dir);
        approvals.register(sid, suspended("c1", "c2"), RUN, "u1", "acc-1");
        var approve = ApprovalDecision.parse("approve");

        assertNull(coordinator.resume("missing", approve, sid, null));
        assertNull(coordinator.resume("c1", approve, "other-session", null));

        var held = runs.tryAcquire(sid);
        try {
            var busy = (ChatAgent.ChatResponse.BusyResponse) resume("c1", approve);
            assertEquals(2, busy.pendingHitl(), "busy 暴露本批未决卡数");
            assertEquals("会话正在处理另一条消息，请稍候再审批。", busy.text());
        } finally {
            held.close();
        }

        assertTrue(journalFiles().isEmpty(), "未 admit 的请求不得开 journal");
        assertEquals(0, engineCalls.get());
        assertEquals(0, afterCompletion.get());
    }

    @Test
    void partialDecisionOpensClosedJournalThenCompleteCallsEngineOnce(@TempDir Path dir)
        throws Exception {
        setup(dir);
        approvals.register(sid, suspended("c1", "c2"), RUN, "u1", "acc-1");

        var partial = resume("c1", ApprovalDecision.parse("approve"));
        assertEquals("cards:1", partial.text());
        assertEquals(0, engineCalls.get());
        assertEquals(1, afterCompletion.get());
        var firstJournal = journalFiles();
        assertEquals(1, firstJournal.size(), "partial 提交同样会开一轮 journal");
        assertTrue(lastLine(firstJournal.get(0)).contains("\"status\":\"closed\""));
        assertEquals(1, approvals.pendingCards(sid));

        var complete = resume("c2", ApprovalDecision.parse("reject"));
        assertEquals("engine-ok", complete.text());
        assertEquals(1, engineCalls.get(), "complete 只调用 engine 一次");
        assertEquals(2, afterCompletion.get());
        assertEquals(2, journalFiles().size(), "每张卡一次 journal");
        assertTrue(approvals.pending(sid).isEmpty());
    }

    @Test
    void engineListenerIsWrappedByJournalAndForwarded(@TempDir Path dir) throws Exception {
        setup(dir);
        var delegateDeltas = new AtomicInteger();
        var delegateTools = new AtomicInteger();
        var delegate = new ChatAgent.ChatListener() {
            @Override public void onToolUse(AgentRunner.ToolUse use) { delegateTools.incrementAndGet(); }
            @Override public void onDelta(String delta) { delegateDeltas.incrementAndGet(); }
        };
        engineBehavior = new ConsumerHolder() {
            @Override void accept(ChatAgent.ChatListener listener) {
                listener.onDelta("增量");
                listener.onToolUse(new AgentRunner.ToolUse("get_quote", "{}", "ok", 5,
                    AgentRunner.ToolUse.Status.OK, null));
                listener.onUsage(new LlmUsage(1, 0, 1));
            }
        };
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");

        var response = coordinator.resume("c1", ApprovalDecision.parse("approve"), sid, delegate);

        assertEquals("engine-ok", response.text());
        assertEquals(1, delegateDeltas.get(), "delegate 必须收到 delta");
        assertEquals(1, delegateTools.get(), "delegate 必须收到 tool");
        var files = journalFiles();
        assertEquals(1, files.size());
        var raw = Files.readString(files.get(0), StandardCharsets.UTF_8);
        assertTrue(raw.contains("\"t\":\"delta\""), raw);
        assertTrue(raw.contains("\"t\":\"tool\""), raw);
        assertTrue(raw.contains("\"t\":\"usage\""), raw);
        assertTrue(lastLine(files.get(0)).contains("\"status\":\"closed\""));
    }

    @Test
    void persistedFalseAbandonsJournalAndLeavesItRecoverable(@TempDir Path dir) throws Exception {
        setup(dir);
        engineBehavior = new ConsumerHolder() {
            @Override void accept(ChatAgent.ChatListener listener) {
                runs.active(sid).setLastAppendPersisted(false);
            }
        };
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");

        var response = resume("c1", ApprovalDecision.parse("approve"));

        assertEquals("engine-ok", response.text());
        var files = journalFiles();
        assertEquals(1, files.size());
        assertFalse(Files.readString(files.get(0), StandardCharsets.UTF_8)
            .contains("\"t\":\"end\""), "未落盘不得写 end");
        var runId = files.get(0).getFileName().toString().replace(".jsonl", "");
        assertTrue(journals.skipped(sid, runId), "必须登记 abandon");
        assertEquals(1, afterCompletion.get());

        var recovered = new AtomicInteger();
        new ChatJournalService(dir).recover(sid, r -> {
            recovered.incrementAndGet();
            return true;
        });
        assertEquals(1, recovered.get(), "新进程必须能恢复未落盘的轮次");
    }

    @Test
    void engineExceptionStillClosesJournalAndReleasesRun(@TempDir Path dir) throws Exception {
        setup(dir);
        engineFailure = new IllegalStateException("engine boom");
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");

        assertThrows(IllegalStateException.class, () -> resume("c1", ApprovalDecision.parse("approve")));

        var files = journalFiles();
        assertEquals(1, files.size());
        assertTrue(lastLine(files.get(0)).contains("\"status\":\"closed\""),
            "异常也要正常收尾 journal");
        assertNull(runs.active(sid));
        assertNull(runs.current());
        assertEquals(1, afterCompletion.get());
        assertFalse(Thread.currentThread().isInterrupted(), "收尾必须清理中断位");
    }

    @Test
    void degradedSkipsEngineRemembersAndClosesJournal(@TempDir Path dir) throws Exception {
        setup(dir);
        hitl.put(new ChatHitlStore.Pending(sid, "b-degraded",
            List.of(new ChatHitlStore.Call("c1", "backfill_data", "{\"x\":1}", "r", false, false)),
            Map.of(), null, null, Instant.now().toString()));

        var response = resume("c1", ApprovalDecision.parse("approve"));

        assertTrue(response.text().contains("审批单因服务重启丢失了执行上下文"));
        assertEquals(1, remembered.size());
        assertEquals(response.text(), remembered.get(0));
        assertEquals(0, engineCalls.get(), "降级不得进入 engine");
        assertEquals(1, afterCompletion.get());
        var files = journalFiles();
        assertEquals(1, files.size());
        assertTrue(lastLine(files.get(0)).contains("\"status\":\"closed\""));
    }

    @Test
    void duplicateDecisionReturnsCardsWithoutReauditButStillCompletesRun(@TempDir Path dir)
        throws Exception {
        setup(dir);
        approvals.register(sid, suspended("c1", "c2"), RUN, "u1", "acc-1");

        assertEquals("cards:1", resume("c1", ApprovalDecision.parse("approve")).text());
        assertEquals("cards:1", resume("c1", ApprovalDecision.parse("reject")).text(),
            "重复提交仍显示剩余卡");

        assertEquals(2, cardCalls.get());
        assertEquals(0, engineCalls.get());
        assertEquals(2, afterCompletion.get());
        assertEquals(2, journalFiles().size());
        var auditLines = Files.readAllLines(dir.resolve("audit").resolve("approvals.jsonl"));
        long decisions = auditLines.stream()
            .filter(l -> {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(l);
                return o != null && "decision".equals(o.getString("event"));
            })
            .count();
        assertEquals(1, decisions, "重复决策不得重复写审计");
    }

    @Test
    void completedBatchRepeatReturnsNullNotResumingText(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1"), RUN, "u1", "acc-1");

        assertEquals("engine-ok", resume("c1", ApprovalDecision.parse("approve")).text());
        assertNull(resume("c1", ApprovalDecision.parse("approve")),
            "complete 后批次已移出：重复提交走 get(null) 而非 duplicate+complete 分支");
        assertEquals(1, engineCalls.get());
        assertEquals(1, afterCompletion.get());
    }

    @Test
    void afterCompletionObservesReleasedRunInAllAdmittedPaths(@TempDir Path dir) {
        setup(dir);
        approvals.register(sid, suspended("c1", "c2"), RUN, "u1", "acc-1");

        resume("c1", ApprovalDecision.parse("approve"));   // partial
        assertEquals(Boolean.TRUE, runReleasedAtCompletion.get(),
            "afterCompletion 必须在 run.close 之后、active 已释放时调用");

        engineFailure = new IllegalStateException("boom");
        assertThrows(IllegalStateException.class,
            () -> resume("c2", ApprovalDecision.parse("approve")));   // complete + engine 异常
        assertEquals(Boolean.TRUE, runReleasedAtCompletion.get());
        assertEquals(2, afterCompletion.get());
    }

    // ── ChatAgent 公开委托 ─────────────────────────────────────────

    @Test
    void chatAgentResumeOverloadsDelegateWithoutRegression() {
        var chat = new ChatAgent(null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, false);

        assertNull(chat.resume("missing", "approve", "s1"));
        assertNull(chat.resume("missing", ApprovalDecision.parse("approve"), "s1"));
        assertNull(chat.resume("missing", ApprovalDecision.parse("approve"), "s1", null));
        assertNull(chat.resume("missing", ApprovalDecision.parse("approve"), null));

        var invalid = chat.resume("missing", "bogus", "s1");
        assertNotNull(invalid);
        assertTrue(invalid.text().contains("未知审批动作"), invalid.text());
        assertTrue(invalid.text().contains("approve/allow、reject/deny、skip"));
    }
}
