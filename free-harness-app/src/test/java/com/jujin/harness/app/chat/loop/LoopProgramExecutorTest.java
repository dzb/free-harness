package com.jujin.harness.app.chat.loop;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.ProgramTask;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 执行器结果映射：无主会话 / 忙 / 审批 / 错误 / 成功，且不需要构造 ChatAgent。 */
class LoopProgramExecutorTest {

    private static final LoopProgramExecutor.Owner OWNER =
        new LoopProgramExecutor.Owner("u1", "default");

    private static ProgramTask task(String sessionId) {
        return new ProgramTask("loop-1", sessionId, ProgramSource.LOOP, "看自选股", 0, Map.of());
    }

    private static ProgramResult run(LoopProgramExecutor.SessionLookup lookup,
                                     LoopProgramExecutor.ChatInvoker invoker,
                                     String sessionId) {
        return new LoopProgramExecutor(lookup, invoker).execute(task(sessionId));
    }

    @Test
    void missingOwnerFailsWithoutInvokingChat() {
        AtomicReference<LoopProgramExecutor.Owner> called = new AtomicReference<>();
        var result = run(sid -> null, (owner, task) -> {
            called.set(owner);
            return ChatAgent.ChatResponse.text("never");
        }, "s1");

        assertEquals(ProgramResult.Status.FAILED, result.status());
        assertEquals("会话不存在或已删除: s1", result.error());
        assertNull(called.get(), "无主会话不得调用 ChatAgent");
    }

    @Test
    void busyWithPendingApprovalWaits() {
        var result = run(sid -> OWNER, (owner, task) ->
            ChatAgent.ChatResponse.busy("s1", 2, "有未决审批"), "s1");

        assertEquals(ProgramResult.Status.WAITING, result.status());
        assertEquals("等待工具审批", result.error());
    }

    @Test
    void busyWithoutPendingApprovalSkips() {
        var result = run(sid -> OWNER, (owner, task) ->
            ChatAgent.ChatResponse.busy("s1", 0, "上一条还在处理中"), "s1");

        assertEquals(ProgramResult.Status.SKIPPED, result.status());
        assertEquals("上一条还在处理中", result.error());
    }

    @Test
    void approvalResponseWaits() {
        var result = run(sid -> OWNER, (owner, task) ->
            new ChatAgent.ChatResponse.ApprovalResponse("待审批", "s1", "b-1",
                List.of(), null, null, null), "s1");

        assertEquals(ProgramResult.Status.WAITING, result.status());
        assertEquals("等待工具审批", result.error());
    }

    @Test
    void errorResponseFails() {
        var result = run(sid -> OWNER, (owner, task) ->
            ChatAgent.ChatResponse.error("LLM 不可用"), "s1");

        assertEquals(ProgramResult.Status.FAILED, result.status());
        assertEquals("LLM 不可用", result.error());
    }

    @Test
    void textResponseSucceedsAndUsesSessionOwner() {
        AtomicReference<LoopProgramExecutor.Owner> seenOwner = new AtomicReference<>();
        AtomicReference<ProgramTask> seenTask = new AtomicReference<>();
        var result = run(sid -> OWNER, (owner, task) -> {
            seenOwner.set(owner);
            seenTask.set(task);
            return ChatAgent.ChatResponse.text("今日自选股无异常");
        }, "s1");

        assertEquals(ProgramResult.Status.SUCCESS, result.status());
        assertEquals("今日自选股无异常", result.text());
        assertEquals(OWNER, seenOwner.get());
        assertEquals("s1", seenTask.get().sessionId());
        assertEquals("看自选股", seenTask.get().prompt());
    }

    @Test
    void nullResponseFails() {
        var result = run(sid -> OWNER, (owner, task) -> null, "s1");
        assertEquals(ProgramResult.Status.FAILED, result.status());
    }
}
