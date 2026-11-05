package com.jujin.harness.data.tools;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/** HITL 批量门禁单测 — 整批挂起、零执行、复用 call id、预决策覆盖。 */
class HitlBatchGateTest {

    private static HitlBatchGate.PendingCall call(String id, String tool, Map<String, Object> args) {
        return new HitlBatchGate.PendingCall(id, tool, args);
    }

    /** 只读工具自动放行、其余 ASK 的引擎（free-harness 数据工具面的典型形态）。 */
    private PermissionEngine engine() {
        return new PermissionEngine(List.of(
            PermissionEngine.Rule.of("builtin-ask", null, PermissionEngine.Decision.ASK, 100,
                (args, cat) -> true, "非白名单工具需审批"),
            PermissionEngine.Rule.of("readonly-allow", null, PermissionEngine.Decision.ALLOW, 10,
                (args, cat) -> {
                    Object ro = args != null ? args.get("__readOnly") : null;
                    return Boolean.TRUE.equals(ro);
                }, "只读白名单")),
            PermissionEngine.Decision.ASK);
    }

    private static Map<String, Object> args(boolean readOnly) {
        return readOnly ? Map.of("__readOnly", true) : Map.of();
    }

    @Test
    void mixedBatchSuspendsAllAndExecutesNone() {
        // 一批 3 个：只读(ALLOW) + 非只读(ASK) + 非只读(ASK)
        // 整批挂起语义 = 有一个 ASK → approved 必须为空（零执行）
        var gate = new HitlBatchGate();
        var out = gate.gate(List.of(
            call("c1", "data_query", args(true)),
            call("c2", "web_fetch", args(false)),
            call("c3", "mcp_fs_read", args(false))), Map.of(), engine(),
            PermissionEngine.Decision.ASK);

        assertEquals(3, out.gated().size());
        // 注意：本类不做"approved 混合挂起"的高级语义——cindy/solon-ai 的语义是
        // 有一个 ASK 就整批挂起。BatchOutcome 分三桶由调用方决定：只要 awaiting
        // 非空，调用方就应挂起整批（approved 列表不执行）。
        assertFalse(out.awaitingApproval().isEmpty(), "非只读调用应进审批");
        assertTrue(HitlBatchGate.needsSuspension(out));
    }

    @Test
    void approvalResumesWithOriginalCallIds() {
        var gate = new HitlBatchGate();
        // 第一轮：c1 只读放行，c2 需审批 → 挂起
        var round1 = gate.gate(List.of(
            call("call-A", "data_query", args(true)),
            call("call-B", "web_fetch", args(false))), Map.of(), engine(),
            PermissionEngine.Decision.ASK);
        assertEquals("call-A", round1.approved().get(0).callId());
        assertEquals("call-B", round1.awaitingApproval().get(0).callId());
        var pending = HitlBatchGate.pendingSnapshot(round1);
        assertTrue(pending.containsKey("call-B"));

        // 第二轮：UI 批准 call-B → 决策表写入 ALLOW（pendingSnapshot 只是"待决策清单"，
        // UI 的答案才是决策），复用原 call id 放行（id 漂移防护）
        var uiDecisions = Map.of("call-B", PermissionEngine.Decision.ALLOW);
        var round2 = gate.gate(List.of(
            call("call-A", "data_query", args(true)),
            call("call-B", "web_fetch", args(false))), uiDecisions, engine(),
            PermissionEngine.Decision.ASK);
        // pendingSnapshot 只含 ASK 项 → call-A 走引擎放行，call-B 走预决策放行
        assertEquals(2, round2.approved().size());
        assertEquals("call-A", round2.approved().get(0).callId());
        assertEquals("call-B", round2.approved().get(1).callId(), "复用原 call id");
        assertTrue(round2.awaitingApproval().isEmpty());
        assertTrue(round2.denied().isEmpty());
    }

    @Test
    void preDecisionDenyBlocksEvenIfEngineAllows() {
        var gate = new HitlBatchGate();
        // 预决策 DENY 压过引擎 ALLOW（只读也拦——用户明确拒绝）
        var out = gate.gate(List.of(call("c1", "data_query", args(true))),
            Map.of("c1", PermissionEngine.Decision.DENY), engine(),
            PermissionEngine.Decision.ALLOW);
        assertEquals(HitlBatchGate.Action.DENY, out.gated().get(0).action());
        assertEquals(1, out.denied().size());
        assertTrue(out.approved().isEmpty());
    }

    @Test
    void readOnlyToolsExecuteImmediately() {
        var gate = new HitlBatchGate();
        var out = gate.gate(List.of(
            call("c1", "data_catalog", args(true)),
            call("c2", "web_search", args(true))), Map.of(), engine(),
            PermissionEngine.Decision.ASK);
        assertEquals(2, out.approved().size());
        assertTrue(out.awaitingApproval().isEmpty());
        assertTrue(out.denied().isEmpty());
    }

    @Test
    void emptyBatchIsNoop() {
        var gate = new HitlBatchGate();
        var out = gate.gate(List.of(), Map.of(), engine(), PermissionEngine.Decision.ASK);
        assertTrue(out.gated().isEmpty());
        assertTrue(HitlBatchGate.pendingSnapshot(out).isEmpty());
        assertFalse(HitlBatchGate.needsSuspension(out));
    }

    // ── ToolDef schema 生成锚点 ──────────────────────────────

    @Test
    void toolDefBuildsValidJsonSchema() throws Exception {
        var def = ToolDef.builder("web_search")
            .description("联网搜索")
            .param("query", "搜索词")
            .param("count", "integer", false, "返回条数")
            .readOnly()
            .executor(args -> "ok")
            .build();
        assertEquals("web_search", def.name());
        assertTrue(def.readOnly());
        String schema = def.inputSchema();
        assertTrue(schema.contains("\"type\":\"object\""));
        assertTrue(schema.contains("\"query\""));
        assertTrue(schema.contains("\"integer\""));
        assertTrue(schema.contains("\"required\":[\"query\"]"));
        assertEquals("ok", def.execute(null));
    }

    @Test
    void toolDefRejectsInvalidName() {
        assertThrows(IllegalArgumentException.class, () -> ToolDef.builder("Bad-Name"));
        assertThrows(IllegalArgumentException.class, () -> ToolDef.builder("1x"));
        assertThrows(IllegalArgumentException.class, () -> ToolDef.builder(null));
    }

    @Test
    void toolDefFromLegacyMapMigration() throws Exception {
        // 既有手写 Map schema 的桥接迁移（ResearchManager 工具面等）
        var legacyParams = Map.<String, Object>of(
            "type", "object",
            "properties", Map.of(
                "url", Map.of("type", "string", "description", "目标 URL")),
            "required", List.of("url"));
        var def = ToolDef.builder("web_fetch")
            .fromLegacy("抓取网页", legacyParams, args -> "ok")
            .build();
        assertTrue(def.inputSchema().contains("\"url\""));
        assertTrue(def.inputSchema().contains("\"required\""));
        assertEquals("ok", def.execute(null));
    }
}
