package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.app.chat.subagent.SubagentProfile;
import com.jujin.harness.app.chat.subagent.SubagentResult;
import com.jujin.harness.app.goal.GoalStore;
import com.jujin.harness.diagnosis.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子代理端到端：假 LLM + 空工具面跑通 runSubagent；父会话历史不被写入；
 * 父 ActiveRun 已取消时子代理不得返回成功。
 */
class SubagentRunTest {

    /** 只答一轮的假 LLM（不调用工具）。 */
    private static LlmClient singleAnswerClient(String answer) {
        return new LlmClient() {
            @Override public JsonObject chatStructured(String systemPrompt, String userMessage) {
                throw new UnsupportedOperationException("subagent test: chatStructured unused");
            }

            @Override public JsonObject chatWithTools(String systemPrompt, String userMessage,
                                                      List<ToolDef> tools, ToolExecutor executor,
                                                      int maxTurns) {
                throw new UnsupportedOperationException("subagent test: chatWithTools unused");
            }

            @Override public TurnReply chatTurn(List<Map<String, Object>> messages,
                                                List<ToolDef> tools) {
                return new TurnReply(answer, List.of(), null);
            }
        };
    }

    /** SubagentProfile 里的 9 个能力都挂一个空工具面（避免 registry 找不到能力）。 */
    private static List<Ability> stubAbilities() {
        var out = new ArrayList<Ability>();
        for (String id : SubagentProfile.ABILITY_IDS) {
            out.add(new Ability() {
                @Override public String id() { return id; }
                @Override public String title() { return id; }
                @Override public String whenToUse() { return "test stub"; }
                @Override public List<ToolDef> tools(Bindings run) { return List.of(); }
            });
        }
        return out;
    }

    private static ChatAgent agent(ChatSessionStore sessions, LlmClient client) {
        var registry = new AbilityRegistry(stubAbilities());
        var runtime = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        return new ChatAgent(null, null, null, null, sessions, null, null, null,
            client, registry, runtime, null, null, new GoalStore(), null, false);
    }

    @Test
    void subagentAnswersWithoutTouchingParentHistory() {
        var sessions = new ChatSessionStore(false);
        String sid = sessions.createSession("u1", "default");
        var chat = agent(sessions, singleAnswerClient("子代理结论"));

        var result = chat.runSubagent("查一下 600519 的估值", sid, "default");

        assertTrue(result.ok(), result.status() + ": " + result.error());
        assertEquals("子代理结论", result.answer());
        assertTrue(result.turns() >= 1, "至少一轮");
        assertTrue(sessions.getMessages(sid).isEmpty(), "子代理不得写入父会话历史");
    }

    @Test
    void cancelledParentMakesSubagentNonSuccess() {
        var sessions = new ChatSessionStore(false);
        String sid = sessions.createSession("u1", "default");
        var chat = agent(sessions, singleAnswerClient("不应返回的结论"));
        var run = chat.coordinator().tryAcquire(sid);
        try {
            assertTrue(chat.coordinator().stop(sid), "父 run 应被取消");

            var result = chat.runSubagent("查一下 600519 的估值", sid, "default");

            assertEquals(SubagentResult.Status.CANCELLED, result.status(),
                "父已取消，子代理必须返回 CANCELLED");
            assertTrue(sessions.getMessages(sid).isEmpty());
        } finally {
            chat.coordinator().clearCurrent();
            Thread.interrupted();
            if (run != null) run.close();
        }
    }

    @Test
    void detachedSubagentIgnoresParentCancellation() {
        var sessions = new ChatSessionStore(false);
        String sid = sessions.createSession("u1", "default");
        var chat = agent(sessions, singleAnswerClient("独立结论"));
        var run = chat.coordinator().tryAcquire(sid);
        try {
            assertTrue(chat.coordinator().stop(sid), "父 run 已被取消");

            var result = chat.runSubagentDetached("查一下 600519 的估值", sid, "default");

            assertTrue(result.ok(), "detached 任务不得继承父取消: " + result.status());
            assertEquals("独立结论", result.answer());
            assertTrue(sessions.getMessages(sid).isEmpty());
        } finally {
            chat.coordinator().clearCurrent();
            Thread.interrupted();
            if (run != null) run.close();
        }
    }

    @Test
    void clearSessionCancelsAsyncSubagentTasks() throws Exception {
        var sessions = new ChatSessionStore(false);
        String sid = sessions.createSession("u1", "default");
        var release = new java.util.concurrent.CountDownLatch(1);
        var started = new java.util.concurrent.CountDownLatch(1);
        var manager = new com.jujin.harness.app.chat.subagent.SubagentTaskManager(
            (prompt, sessionId, accountId) -> {
                started.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
                return com.jujin.harness.app.chat.subagent.SubagentResult.success(
                    "late", 1, List.of());
            });
        var registry = new AbilityRegistry(stubAbilities());
        var runtime = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var chat = new ChatAgent(null, null, null, null, sessions, null, null, null,
            singleAnswerClient("x"), registry, runtime, null, null, new GoalStore(), null,
            false, manager);
        var task = manager.start("慢任务", sid, "default");
        assertTrue(task.ok());
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
        try {
            chat.clearSession(sid);
            var status = manager.status(task.taskId(), sid);
            assertEquals("cancelled", status.status(), "清空会话必须级联取消异步子代理任务");
        } finally {
            release.countDown();
        }
    }

    @Test
    void validatesInput() {
        var sessions = new ChatSessionStore(false);
        String sid = sessions.createSession("u1", "default");
        var chat = agent(sessions, singleAnswerClient("x"));

        assertEquals(SubagentResult.Status.FAILED,
            chat.runSubagent(" ", sid, "default").status());
        assertEquals(SubagentResult.Status.FAILED,
            chat.runSubagent("任务", " ", "default").status());
    }

    @Test
    void clearSessionCascadesToProgramInbox() {
        var sessions = new ChatSessionStore(false);
        String sid = sessions.createSession("u1", "default");
        var inbox = new com.jujin.harness.app.chat.program.ProgramInboxStore(false);
        inbox.record(sid, new com.jujin.harness.app.chat.program.ProgramNotice(
            "pn1", sid, com.jujin.harness.app.chat.program.ProgramSource.LOOP, "t1",
            com.jujin.harness.app.chat.program.ProgramNotice.Status.SUCCESS,
            "完成", "摘要", System.currentTimeMillis(), 0L));
        var registry = new AbilityRegistry(stubAbilities());
        var runtime = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var chat = new ChatAgent(null, null, null, null, sessions, null, null, null,
            singleAnswerClient("x"), registry, runtime, null, null, new GoalStore(), null,
            false, null, inbox);

        chat.clearSession(sid);

        assertTrue(inbox.list(sid, false).isEmpty(), "清会话必须级联清空程序通知");
        inbox.emit(new com.jujin.harness.app.chat.program.ProgramNotice(
            "pn-late", sid, com.jujin.harness.app.chat.program.ProgramSource.LOOP, "t2",
            com.jujin.harness.app.chat.program.ProgramNotice.Status.SUCCESS,
            "迟到", "摘要", System.currentTimeMillis(), 0L));
        assertTrue(inbox.list(sid, false).isEmpty(), "清会话后迟到通知必须丢弃");
    }
}
