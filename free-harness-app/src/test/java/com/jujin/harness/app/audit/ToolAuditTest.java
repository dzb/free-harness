package com.jujin.harness.app.audit;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolAuditEvent;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 工具审计 JSONL：追加/白名单/并发/坏行/写失败/权限/轮转/查询/集成。 */
class ToolAuditTest {

    @TempDir
    Path dir;

    private static ToolAuditEvent event(long ts, String tool, ToolAuditEvent.Status status,
                                        String session) {
        return new ToolAuditEvent("ta-" + ts, ts, session, tool, "fp-" + tool,
            ToolDef.ResourceClass.HEAVY, ToolDef.SideEffect.READ, status,
            "ok", 12L, 100, false, false, "reason-" + tool);
    }

    private ToolAudit audit(long maxBytes, int keep) {
        return new ToolAudit(dir.resolve("tools.jsonl"), maxBytes, keep);
    }

    @Test
    void appendWritesWhitelistedLineOnly() throws Exception {
        var audit = audit(1_000_000, 2);
        audit.emit(event(100, "get_quote", ToolAuditEvent.Status.OK, "s1"));

        var lines = Files.readAllLines(dir.resolve("tools.jsonl"));
        assertEquals(1, lines.size());
        var o = JsonUtils.parseObject(lines.get(0));
        for (String key : List.of("ts", "auditId", "session", "tool", "argsFingerprint",
            "resourceClass", "sideEffect", "status", "errorKind", "elapsedMs", "outputChars",
            "degraded", "legacy", "reason")) {
            assertTrue(o.containsKey(key), "缺字段 " + key);
        }
        assertEquals(14, o.size(), "不得出现白名单外字段（参数/结果原文）: " + o);
        assertEquals("get_quote", o.getString("tool"));
        assertEquals("HEAVY", o.getString("resourceClass"));
    }

    @Test
    void concurrentAppendsProduceValidLines() throws Exception {
        var audit = audit(10_000_000, 2);
        var threads = new java.util.ArrayList<Thread>();
        for (int t = 0; t < 8; t++) {
            int tt = t;
            threads.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 25; i++) {
                    audit.emit(event(1_000 + tt * 100 + i, "tool_" + tt,
                        ToolAuditEvent.Status.OK, "s" + tt));
                }
            }));
        }
        for (var t : threads) t.join(5_000);

        var lines = Files.readAllLines(dir.resolve("tools.jsonl"));
        assertEquals(200, lines.size());
        for (String line : lines) assertNotNull(JsonUtils.parseObject(line));
    }

    @Test
    void badLinesSkippedInQuery() throws Exception {
        var audit = audit(1_000_000, 2);
        audit.emit(event(100, "good_tool", ToolAuditEvent.Status.OK, "s1"));
        Files.writeString(dir.resolve("tools.jsonl"), "{bad json\n",
            StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);

        var items = audit.query(new ToolAuditFilter(null, "good_tool", null, null, null, 10));

        assertEquals(1, items.size());
    }

    @Test
    void wrongFieldTypesAreSkippedNotFatal() throws Exception {
        var audit = audit(1_000_000, 2);
        audit.emit(event(100, "good_tool", ToolAuditEvent.Status.OK, "s1"));
        Files.writeString(dir.resolve("tools.jsonl"),
            "{\"ts\":\"not-a-number\",\"tool\":\"bad\"}\n",
            StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);

        var items = audit.query(new ToolAuditFilter(null, null, null, null, null, 10));

        assertEquals(1, items.size(), "字段类型错误的行必须跳过: " + items);
        assertEquals("good_tool", items.get(0).get("tool"));
    }

    @Test
    void existingFilePermissionsAreTightenedOnAppend() throws Exception {
        var path = dir.resolve("tools.jsonl");
        Files.writeString(path, "", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(path, Set.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ));
        } catch (UnsupportedOperationException ignored) {
            return;
        }
        var audit = audit(1_000_000, 2);
        audit.emit(event(1, "t", ToolAuditEvent.Status.OK, "s"));

        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(path));
    }

    @Test
    void writeFailureIsFailOpen() throws Exception {
        var broken = new ToolAudit(dir.resolve("blocked").resolve("tools.jsonl"), 1_000, 2);
        Files.writeString(dir.resolve("blocked"), "x", StandardCharsets.UTF_8);
        // 目录本身是文件 → 追加失败，但 emit 不抛
        assertDoesNotThrow(() -> broken.emit(event(1, "t", ToolAuditEvent.Status.OK, "s")));
    }

    @Test
    void permissionsAreOwnerOnly() throws Exception {
        var audit = audit(1_000_000, 2);
        audit.emit(event(1, "t", ToolAuditEvent.Status.OK, "s"));
        try {
            var perms = Files.getPosixFilePermissions(dir.resolve("tools.jsonl"));
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms);
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 环境跳过
        }
    }

    @Test
    void rotationKeepsConfiguredFilesAndDeletesOldest() throws Exception {
        var audit = audit(2048, 2);
        for (int i = 0; i < 60; i++) {
            audit.emit(event(i, "tool_" + i, ToolAuditEvent.Status.OK, "s"));
        }
        assertTrue(Files.exists(dir.resolve("tools.1.jsonl")));
        assertTrue(Files.exists(dir.resolve("tools.2.jsonl")));
        assertFalse(Files.exists(dir.resolve("tools.3.jsonl")),
            "keepFiles=2 不得保留第 3 个轮转文件");
        assertTrue(Files.size(dir.resolve("tools.jsonl")) <= 2048);
    }

    @Test
    void queryFiltersLimitAndDescending() {
        var audit = audit(10_000_000, 2);
        audit.emit(event(300, "a", ToolAuditEvent.Status.OK, "s1"));
        audit.emit(event(200, "b", ToolAuditEvent.Status.DENIED, "s1"));
        audit.emit(event(100, "a", ToolAuditEvent.Status.FAILED, "s2"));

        var all = audit.query(new ToolAuditFilter(null, null, null, null, null, null));
        assertEquals(List.of(300L, 200L, 100L), all.stream()
            .map(m -> (Long) m.get("ts")).toList(), "新→旧");

        assertEquals(2, audit.query(new ToolAuditFilter("s1", null, null, null, null, null)).size());
        assertEquals(2, audit.query(new ToolAuditFilter(null, "a", null, null, null, null)).size());
        assertEquals(1, audit.query(new ToolAuditFilter(null, null, "DENIED", null, null, null))
            .size());
        assertEquals(2, audit.query(new ToolAuditFilter(null, null, null, 150L, null, null)).size());
        assertEquals(1, audit.query(new ToolAuditFilter(null, null, null, null, 150L, null)).size());
        assertEquals(1, audit.query(new ToolAuditFilter(null, null, null, null, null, 1)).size());
        assertEquals(200, new ToolAuditFilter(null, null, null, null, null, 999).effectiveLimit());
    }

    @Test
    void queryMergesRotatedFiles() {
        var audit = audit(2048, 2);
        for (int i = 0; i < 60; i++) {
            audit.emit(event(i, "tool_" + i, ToolAuditEvent.Status.OK, "s"));
        }
        int total = audit.query(new ToolAuditFilter(null, null, null, null, null, 200)).size();
        assertTrue(total > 1, "查询必须合并 active 与轮转文件");
    }

    // ── ToolRuntime 集成 ──────────────────────────────────

    private static final Ability OWNER = new Ability() {
        @Override public String id() { return "t"; }
        @Override public String title() { return "T"; }
        @Override public String whenToUse() { return "W"; }
        @Override public List<ToolDef> tools(Bindings run) { return List.of(); }
    };

    private static ToolFace face(ToolDef... tools) {
        var owners = new java.util.LinkedHashMap<String, Ability>();
        for (ToolDef t : tools) owners.put(t.name(), OWNER);
        return new ToolFace(AgentSpec.of("ag", "A", List.of()),
            List.of(tools), List.of(OWNER), Map.copyOf(owners));
    }

    private static ToolDef tool(String name, boolean readOnly, ToolDef.Executor e) {
        var b = ToolDef.builder(name).description("d");
        if (readOnly) b.readOnly();
        return b.executor(e).build();
    }

    @Test
    void runtimeIntegrationWritesOneLinePerCallWithoutRawArgs() {
        var audit = audit(10_000_000, 2);
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.setAuditSink(audit);
        rt.setSessionId("sess-1");

        rt.dispatch(face(tool("ok_tool", true, a -> "结果正文 SECRET_OUT")), "ok_tool",
            JsonUtils.parseObject("{\"code\":\"600519\"}"));
        rt.dispatch(face(tool("fail_tool", true, a -> {
            throw new IllegalStateException("boom");
        })), "fail_tool", JsonUtils.parseObject("{}"));
        rt.dispatch(face(tool("ask_tool", false, a -> "ran")), "ask_tool",
            JsonUtils.parseObject("{}"));

        var items = audit.query(new ToolAuditFilter("sess-1", null, null, null, null, 50));
        assertEquals(3, items.size());
        assertEquals(Set.of("OK", "FAILED", "APPROVAL_REQUIRED"),
            items.stream().map(m -> String.valueOf(m.get("status")))
                .collect(java.util.stream.Collectors.toSet()));
        String raw = String.join("\n", items.toString());
        assertFalse(raw.contains("600519"), "审计不得包含参数原文");
        assertFalse(raw.contains("SECRET_OUT"), "审计不得包含结果正文");
    }

    @Test
    void sinkFailureDoesNotAffectDispatch() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.setAuditSink(e -> { throw new IllegalStateException("sink boom"); });
        assertEquals("ok", rt.dispatch(face(tool("safe_t", true, a -> "ok")), "safe_t",
            JsonUtils.parseObject("{}")));
    }

    @Test
    void snapshotCountsStatusToolTimestampAndFiles() throws Exception {
        var audit = audit(10_000_000, 2);
        audit.emit(event(100, "tool_a", ToolAuditEvent.Status.OK, "s"));
        audit.emit(event(200, "tool_a", ToolAuditEvent.Status.OK, "s"));
        audit.emit(event(300, "tool_b", ToolAuditEvent.Status.DENIED, "s"));

        var snap = audit.snapshot();

        assertEquals(3L, snap.get("recorded"));
        assertEquals(0L, snap.get("writeFailures"));
        assertEquals(300L, snap.get("lastTimestamp"));
        assertEquals(Map.of("OK", 2L, "DENIED", 1L), snap.get("byStatus"));
        assertEquals(Map.of("tool_a", 2L, "tool_b", 1L), snap.get("byTool"));
        assertTrue(((Number) snap.get("fileBytes")).longValue() > 0);
        assertEquals(0, snap.get("rotatedFiles"));
    }

    @Test
    void snapshotCountsWriteFailures() throws Exception {
        var broken = new ToolAudit(dir.resolve("blocked").resolve("tools.jsonl"), 1_000, 2);
        Files.writeString(dir.resolve("blocked"), "x", StandardCharsets.UTF_8);

        broken.emit(event(1, "t", ToolAuditEvent.Status.OK, "s"));

        var snap = broken.snapshot();
        assertEquals(0L, snap.get("recorded"));
        assertEquals(1L, snap.get("writeFailures"));
        assertEquals(0L, snap.get("lastTimestamp"));
    }

    @Test
    void concurrentAppendsDoNotLoseCounts() throws Exception {
        var audit = audit(10_000_000, 2);
        var threads = new java.util.ArrayList<Thread>();
        for (int t = 0; t < 8; t++) {
            int tt = t;
            threads.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 25; i++) {
                    audit.emit(event(1_000 + tt * 100 + i, "tool_" + tt,
                        ToolAuditEvent.Status.OK, "s" + tt));
                }
            }));
        }
        for (var t : threads) t.join(5_000);

        assertEquals(200L, audit.snapshot().get("recorded"));
        assertEquals(8, ((Map<?, ?>) audit.snapshot().get("byTool")).size());
    }

    @Test
    void snapshotReportsRotatedFiles() {
        var audit = audit(2048, 2);
        for (int i = 0; i < 60; i++) {
            audit.emit(event(i, "tool_" + i, ToolAuditEvent.Status.OK, "s"));
        }
        assertTrue(((Number) audit.snapshot().get("rotatedFiles")).intValue() >= 1);
    }
}
