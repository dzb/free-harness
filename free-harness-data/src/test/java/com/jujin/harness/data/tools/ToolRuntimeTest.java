package com.jujin.harness.data.tools;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.data.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.data.ability.AgentSpec;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;


/** ToolRuntime 单测 — 权限裁决（DENY/ASK/ALLOW）、未知名、守卫 HARD 终止、abort 闸。 */
class ToolRuntimeTest {

    private static ToolDef tool(String name, boolean readOnly) {
        var b = ToolDef.builder(name).description("d");
        if (readOnly) b.readOnly();
        return b.executor(args -> "ran:" + name).build();
    }

    private static ToolFace face(ToolDef... tools) {
        return new ToolFace(AgentSpec.of("ag", "Agent", List.of()), List.of(tools), List.of());
    }

    private static final ToolLoopGuard GUARD = new ToolLoopGuard();

    @Test
    void allowExecutesAndReturnsResult() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW), GUARD);
        assertEquals("ran:t1", rt.dispatch(face(tool("t1", true)), "t1",
            JsonUtils.parseObject("{}")));
    }

    @Test
    void denyBlocksExecution() {
        var engine = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("no-t1", "t1", PermissionEngine.Decision.DENY, 10, "禁用")),
            PermissionEngine.Decision.ALLOW);
        var rt = new ToolRuntime(engine, GUARD);
        String out = rt.dispatch(face(tool("t1", true)), "t1", JsonUtils.parseObject("{}"));
        assertTrue(out.contains("拒绝"), out);
        assertTrue(out.contains("禁用"), out);
    }

    @Test
    void askIsNotSilentlyExecuted() {
        var engine = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("ask-t1", "t1", PermissionEngine.Decision.ASK, 10, "需审批")),
            PermissionEngine.Decision.ALLOW);
        var rt = new ToolRuntime(engine, GUARD);
        String out = rt.dispatch(face(tool("t1", true)), "t1", JsonUtils.parseObject("{}"));
        assertTrue(out.contains("待人工审批"), out);
        // 关键：ASK 不得执行（返回里没有执行结果）
        assertFalse(out.contains("ran:"), out);
    }

    @Test
    void unknownToolReadableError() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW), GUARD);
        assertEquals("Unknown tool: nope",
            rt.dispatch(face(tool("t1", true)), "nope", JsonUtils.parseObject("{}")));
    }

    @Test
    void toolFailureBecomesErrorTextNotThrow() {
        var bad = ToolDef.builder("bad").description("d")
            .executor(args -> { throw new RuntimeException("boom"); }).build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW), GUARD);
        assertEquals("Error: boom", rt.dispatch(face(bad), "bad", JsonUtils.parseObject("{}")));
    }

    @Test
    void suspectedLoopInjectsWarningButExecutes() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW),
            new ToolLoopGuard());
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        // 连续 4 次一字不差 → 第 1 层 SUSPECTED（不中断，警告注入结果）
        String out = null;
        for (int i = 0; i < 4; i++) out = rt.dispatch(face(t), "t1", args);
        assertNotNull(out);
        assertTrue(out.contains("[循环守卫]"), out);
        assertTrue(out.contains("ran:t1"), "SUSPECTED 不得吞掉执行结果");
    }

    @Test
    void guardHardStopAbortsAndLatches() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW),
            new ToolLoopGuard());
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        // 连续 30 次（FINAL_CONSECUTIVE_LIMIT）→ HARD → AbortedException
        for (int i = 0; i < 29; i++) {
            rt.dispatch(face(t), "t1", args);
        }
        assertThrows(ToolRuntime.AbortedException.class,
            () -> rt.dispatch(face(t), "t1", args));
        // abort 闸：后续调用不再执行、不再抛，直接返回终止文本
        String after = rt.dispatch(face(t), "t1", args);
        assertTrue(after.contains("守卫终止"), after);
    }

    @Test
    void resetRunClearsTheLatch() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW),
            new ToolLoopGuard());
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        for (int i = 0; i < 30 && !rtBlocked(rt); i++) {
            try { rt.dispatch(face(t), "t1", args); } catch (ToolRuntime.AbortedException ignored) { }
        }
        assertTrue(rt.dispatch(face(t), "t1", args).contains("守卫终止"));
        rt.resetRun();
        // 重置后可再次执行（新 run 不被上一 run 的 abort 闸污染）
        assertEquals("ran:t1", rt.dispatch(face(t), "t1", args));
    }

    private static boolean rtBlocked(ToolRuntime rt) {
        try {
            return rt.dispatch(face(tool("t1", true)), "t1",
                JsonUtils.parseObject("{\"q\":\"x\"}")).contains("守卫终止");
        } catch (ToolRuntime.AbortedException e) { return true; }
    }
}
