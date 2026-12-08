package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.runner.AgentRunner;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HITL 挂起批次：逐张决策、全批齐备才续跑、原子消费与重启降级恢复。
 */
class ChatHitlStoreTest {

    @TempDir
    Path dir;

    private static ChatHitlStore.Pending batch(String sessionId, String batchId, String... callIds) {
        var calls = java.util.Arrays.stream(callIds)
            .map(id -> new ChatHitlStore.Call(id, "memory_write", "{\"k\":\"v\"}",
                "needs approval", false, false))
            .toList();
        return new ChatHitlStore.Pending(sessionId, batchId, calls, Map.of(), null, null,
            Instant.now().toString());
    }

    @Test
    void singleCardCompletesAndIsRemoved() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        store.put(batch("s1", "b1", "call-1"));

        var result = store.decide("s1", "call-1", ApprovalDecision.approve());
        assertNotNull(result);
        assertTrue(result.complete());
        assertFalse(result.duplicate());
        assertNull(store.get("call-1"), "齐备后必须原子移出（防双执行）");
        assertNull(store.decide("s1", "call-1", ApprovalDecision.approve()),
            "批次已续跑，再提交只能 404");
    }

    @Test
    void batchWaitsForEveryCardBeforeCompleting() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        store.put(batch("s1", "b1", "c1", "c2"));

        var first = store.decide("s1", "c1", ApprovalDecision.approve());
        assertNotNull(first);
        assertFalse(first.complete(), "还有一张未决");
        assertEquals(1, first.pending().undecided().size());
        assertNotNull(store.get("c2"));

        var second = store.decide("s1", "c2", ApprovalDecision.skip("这次先不做"));
        assertNotNull(second);
        assertTrue(second.complete());
        assertNull(store.get("c1"));
        assertNull(store.get("c2"));
    }

    @Test
    void duplicateDecisionIsIdempotent() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        store.put(batch("s1", "b1", "c1", "c2"));
        store.decide("s1", "c1", ApprovalDecision.approve());

        var dup = store.decide("s1", "c1", ApprovalDecision.reject("改主意了"));
        assertNotNull(dup);
        assertTrue(dup.duplicate(), "同一张卡重复提交不得覆盖第一次决策");
        assertFalse(dup.complete());
        assertTrue(dup.pending().decisions().get("c1").approved(), "保留第一次批准");
    }

    @Test
    void sessionMismatchIsRejected() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        store.put(batch("s1", "b1", "c1", "c2"));
        assertNull(store.decide("s2", "c1", ApprovalDecision.approve()),
            "不能凭 toolCallId 跨会话批准");
        assertNotNull(store.get("c1"));
    }

    @Test
    void newerBatchOfSameSessionReplacesOldOne() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        store.put(batch("s1", "b1", "c1"));
        store.put(batch("s1", "b2", "c2"));
        assertNull(store.get("c1"), "同会话旧批次作废（一次只允许一批在途）");
        assertNotNull(store.get("c2"));
    }

    @Test
    void persistenceKeepsMetadataButMarksDegraded() {
        var file = dir.resolve("hitl-pending.json");
        var store = new ChatHitlStore(file);
        var p = batch("s1", "b1", "c1", "c2");
        store.put(p);
        store.decide("s1", "c1", ApprovalDecision.reject("不要写入"));

        var reloaded = new ChatHitlStore(file);
        var got = reloaded.get("c1");
        assertNotNull(got, "重启后审批卡不应 404");
        assertTrue(got.degraded(), "suspension/run 不落盘 → 降级态");
        assertEquals(2, got.calls().size());
        assertEquals(1, got.decisions().size(), "已提交的决策也要恢复");
        assertTrue(got.decisions().get("c1").rejected());
    }

    @Test
    void expiredBatchIsInvisible() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        var calls = List.of(new ChatHitlStore.Call("c1", "memory_write", "{}", "r", false, false));
        store.put(new ChatHitlStore.Pending("s1", "b1", calls, Map.of(), null, null,
            Instant.now().minusMillis(ChatHitlStore.TTL_MS + 60_000).toString()));
        assertNull(store.get("c1"));
        assertTrue(store.list("s1").isEmpty());
    }

    @Test
    void persistenceKeepsFullSuspensionForRestartResume() {
        var file = dir.resolve("hitl-pending.json");
        var store = new ChatHitlStore(file);
        var suspended = AgentRunner.Suspended.restore(
            List.of(Map.of("role", "system", "content", "sys"),
                Map.of("role", "assistant", "tool_calls", List.of())),
            List.of(new AgentRunner.SuspendedCall("c1", "memory_write",
                com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"k\":\"v\"}"),
                AgentRunner.CallKind.TOOL,
                com.jujin.harness.agent.tool.PermissionEngine.Decision.ASK, "need approval")),
            List.of(new com.jujin.harness.agent.approval.ApprovalRequest("c1", "memory_write",
                "{\"k\":\"v\"}", "need approval", false, false)),
            "notes", List.of("t1"),
            List.of(new AgentRunner.ToolUse("t1", "{}", "ok", 5,
                AgentRunner.ToolUse.Status.OK, "full")), false);
        var p = new ChatHitlStore.Pending("s1", "b1",
            List.of(new ChatHitlStore.Call("c1", "memory_write", "{\"k\":\"v\"}",
                "need approval", false, false)),
            Map.of(), suspended, Map.of("market", "CN", "code", "600519", "account", "default"),
            Instant.now().toString());
        store.put(p);

        var reloaded = new ChatHitlStore(file);
        var got = reloaded.get("c1");
        assertNotNull(got);
        assertFalse(got.degraded(), "完整挂起态落盘后不再是降级态");
        assertNotNull(got.suspension());
        assertEquals(2, got.suspension().messages.size());
        assertEquals("notes", got.suspension().scratchpad);
        assertEquals(1, got.suspension().batch.size());
        assertEquals("600519", got.run().get("code"));
        var liveRun = ChatRunState.restore(got.run(), null);
        assertEquals(com.jujin.harness.market.Market.CN, liveRun.get("market"),
            "重启后运行绑定可还原为工具面需要的 Market 枚举");

        var result = reloaded.decide("s1", "c1", ApprovalDecision.approve());
        assertNotNull(result);
        assertTrue(result.complete());
        assertNotNull(result.pending().suspension(), "决策后仍能拿到续跑态");
    }
}
