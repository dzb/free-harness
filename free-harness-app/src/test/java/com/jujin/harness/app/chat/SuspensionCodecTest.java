package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.tool.PermissionEngine;

import static org.junit.jupiter.api.Assertions.*;

/** 挂起态 JSON 往返：重启续跑必须还原到挂起点的完整形状。 */
class SuspensionCodecTest {

    private static AgentRunner.Suspended sample() {
        var args = JsonUtils.parseObject("{\"k\":\"v\"}");
        var batch = List.of(
            new AgentRunner.SuspendedCall("c0", "update_notes", JsonUtils.parseObject("{}"),
                AgentRunner.CallKind.NOTES, PermissionEngine.Decision.ALLOW, "内置笔记"),
            new AgentRunner.SuspendedCall("c1", "memory_write", args,
                AgentRunner.CallKind.TOOL, PermissionEngine.Decision.ASK,
                "owner=memory readOnly=false"));
        var pending = List.of(new ApprovalRequest("c1", "memory_write",
            "{\"k\":\"v\"}", "owner=memory readOnly=false", false, false));
        var messages = List.of(
            Map.<String, Object>of("role", "system", "content", "sys"),
            Map.<String, Object>of("role", "assistant", "tool_calls",
                List.of(Map.of("id", "c0", "type", "function",
                    "function", Map.of("name", "update_notes", "arguments", "{}")))));
        var trace = List.of(
            new AgentRunner.ToolUse("get_quote", "{\"code\":\"600519\"}", "ok", 12,
                AgentRunner.ToolUse.Status.OK, "full-result"),
            new AgentRunner.ToolUse("w1", "{}", "skipped", 0,
                AgentRunner.ToolUse.Status.SKIPPED, "skip-result"));
        return AgentRunner.Suspended.restore(messages, batch, pending, "notes here",
            List.of("get_quote", "update_notes"), trace, true, 3, 12345L);
    }

    @Test
    void roundTripsEveryFieldNeededByResume() {
        var original = sample();
        var json = SuspensionCodec.toJson(original);
        var restored = SuspensionCodec.fromJson(json);

        assertNotNull(restored);
        assertEquals(2, restored.messages.size());
        assertEquals("sys", restored.messages.get(0).get("content"));
        assertEquals("notes here", restored.scratchpad);
        assertEquals(List.of("get_quote", "update_notes"), restored.toolsUsed);
        assertTrue(restored.gaveUp);
        assertEquals(3, restored.turn, "续跑预算必须知道挂起发生在第几轮");
        assertEquals(12345L, restored.elapsedMs, "续跑预算必须扣除挂起前的墙钟");

        assertEquals(2, restored.toolTrace.size());
        assertEquals(AgentRunner.ToolUse.Status.OK, restored.toolTrace.get(0).status());
        assertEquals("full-result", restored.toolTrace.get(0).fullResult());
        assertEquals(AgentRunner.ToolUse.Status.SKIPPED, restored.toolTrace.get(1).status());

        assertEquals(2, restored.batch.size());
        assertEquals(AgentRunner.CallKind.NOTES, restored.batch.get(0).kind());
        assertEquals(AgentRunner.CallKind.TOOL, restored.batch.get(1).kind());
        assertEquals(PermissionEngine.Decision.ASK, restored.batch.get(1).preflight());
        assertEquals("memory_write", restored.batch.get(1).toolName());
        assertEquals("v", restored.batch.get(1).args().getString("k"));

        assertEquals(1, restored.pendingApprovals.size());
        assertEquals("c1", restored.pendingApprovals.get(0).callId());
        assertEquals("{\"k\":\"v\"}", restored.pendingApprovals.get(0).argsJson());
        assertFalse(restored.pendingApprovals.get(0).alwaysAsk());

        // 兼容字段从第一张待批卡派生
        assertEquals("c1", restored.toolCallId);
        assertEquals("memory_write", restored.toolName);
    }

    @Test
    void nestedContinuationCarriesApprovalMetadataAcrossRestart() {
        var args = JsonUtils.parseObject("{\"k\":\"v\"}");
        var batch = List.of(new AgentRunner.SuspendedCall("c1#nested-0", "memory_write", args,
            AgentRunner.CallKind.NESTED_CONTINUATION, PermissionEngine.Decision.ALLOW,
            "continuation", "outer note", true));
        var suspended = AgentRunner.Suspended.restore(List.of(), batch, List.of(), "",
            List.of(), List.of(), false);
        var restored = SuspensionCodec.fromJson(SuspensionCodec.toJson(suspended));
        assertNotNull(restored);
        assertEquals(AgentRunner.CallKind.NESTED_CONTINUATION, restored.batch.get(0).kind());
        assertEquals("outer note", restored.batch.get(0).approvalComment());
        assertTrue(restored.batch.get(0).approvalRemember());
    }

    @Test
    void malformedSnapshotFallsBackToNull() {
        var broken = JsonUtils.parseObject("{\"messages\":[],\"batch\":[{\"callId\":\"c1\"}]}");
        assertNull(SuspensionCodec.fromJson(broken), "缺 kind/preflight → 不构造半成品");
        assertNull(SuspensionCodec.fromJson(null));
    }
}
