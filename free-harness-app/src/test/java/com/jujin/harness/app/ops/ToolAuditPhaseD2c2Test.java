package com.jujin.harness.app.ops;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.harness.app.ApiAuthFilter;
import com.jujin.harness.agent.tool.ToolAuditEvent;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.audit.ToolAudit;
import com.jujin.harness.app.audit.ToolAuditFilter;
import com.jujin.harness.app.ops.handler.ToolAuditHandlers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2c-2 补充契约（ToolAuditTest 之外）：
 * 轮转后 limit/倒序/all-lines-valid、fail-open 不改变 dispatch 结果、坏行/白名单边界、
 * 查询 API 的参数/过滤/limit/{loopback, token} 严格鉴权。
 */
class ToolAuditPhaseD2c2Test {

    @TempDir
    Path dir;

    private static ToolAuditEvent event(long ts, String tool, ToolAuditEvent.Status status,
                                        String session) {
        return new ToolAuditEvent("ta-" + ts + "-" + tool, ts, session, tool, "fp-" + tool,
            ToolDef.ResourceClass.HEAVY, ToolDef.SideEffect.READ, status,
            "ok", 1L, 10, false, false, "reason-" + tool);
    }

    private ToolAudit audit(long maxBytes, int keep) {
        return new ToolAudit(dir.resolve("tools.jsonl"), maxBytes, keep);
    }

    @Test
    void rotatedQueryKeepsNewestOrderAndLimit() {
        var audit = audit(2048, 2);
        int total = 0;
        for (int i = 0; i < 80; i++) {
            audit.emit(event(10_000L + i, "tool", ToolAuditEvent.Status.OK, "s"));
            total++;
        }
        assertTrue(Files.exists(dir.resolve("tools.1.jsonl")), "应发生轮转");

        var top = audit.query(new ToolAuditFilter(null, null, null, null, null, 5));
        assertEquals(5, top.size());
        long prev = Long.MAX_VALUE;
        for (var m : top) {
            long ts = (Long) m.get("ts");
            assertTrue(ts < prev, "必须跨轮转倒序: " + top);
            prev = ts;
        }
        assertEquals(10_000L + total - 1, (Long) top.get(0).get("ts"), "最新事件必须排第一");

        // 0/负 limit 被钳到 1，超大被钳到 200
        assertEquals(1, audit.query(new ToolAuditFilter(null, null, null, null, null, 0)).size());
        assertEquals(200, new ToolAuditFilter(null, null, null, null, null, 999).effectiveLimit());
        assertEquals(50, new ToolAuditFilter(null, null, null, null, null, null).effectiveLimit());
    }

    @Test
    void concurrentWritesAcrossRotationStayParseable() throws Exception {
        var audit = audit(4096, 2);
        var threads = new ArrayList<Thread>();
        var seq = new AtomicInteger();
        for (int t = 0; t < 6; t++) {
            int tt = t;
            threads.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 30; i++) {
                    int n = seq.incrementAndGet();
                    audit.emit(event(20_000L + n, "t" + tt + "_" + i,
                        ToolAuditEvent.Status.OK, "s" + tt));
                }
            }));
        }
        for (var th : threads) th.join(10_000);

        var files = new ArrayList<Path>();
        files.add(dir.resolve("tools.jsonl"));
        if (Files.exists(dir.resolve("tools.1.jsonl"))) files.add(dir.resolve("tools.1.jsonl"));
        if (Files.exists(dir.resolve("tools.2.jsonl"))) files.add(dir.resolve("tools.2.jsonl"));
        for (var f : files) {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                assertNotNull(o, "并发写入产生坏行: " + line);
                assertNotNull(o.getLong("ts"), line);
            }
        }
    }

    @Test
    void failOpenLeavesDispatchResultUnchanged() throws Exception {
        Path notDir = dir.resolve("blocked");
        Files.writeString(notDir, "x");
        var broken = new ToolAudit(notDir, 1024, 2);
        assertDoesNotThrow(() -> broken.emit(event(1, "t", ToolAuditEvent.Status.OK, "s")));

        // 通过 ToolRuntime 验证：sink 写失败不影响返回
        var runtime = new com.jujin.harness.agent.tool.ToolRuntime(
            new com.jujin.harness.agent.tool.PermissionEngine(List.of(),
                com.jujin.harness.agent.tool.PermissionEngine.Decision.ALLOW));
        runtime.setAuditSink(broken);
        var owner = new com.jujin.harness.agent.ability.Ability() {
            @Override public String id() { return "t"; }
            @Override public String title() { return "T"; }
            @Override public String whenToUse() { return "W"; }
            @Override public List<ToolDef> tools(Bindings run) { return List.of(); }
        };
        var def = ToolDef.builder("ok_tool").description("d").readOnly()
            .executor(args -> "REAL_RESULT").build();
        var face = new com.jujin.harness.agent.ability.AbilityRegistry.ToolFace(
            com.jujin.harness.agent.ability.AgentSpec.of("a", "A", List.of()),
            List.of(def), List.of(owner), Map.of("ok_tool", owner));

        assertEquals("REAL_RESULT", runtime.dispatch(face, "ok_tool",
            JsonUtils.parseObject("{}")));
    }

    @Test
    void whitelistAndBadLinesAndBoundaries() throws Exception {
        var audit = audit(1_000_000, 2);
        audit.emit(new ToolAuditEvent("ta-edge", 500, "", "tool_x", "fp", null, null,
            ToolAuditEvent.Status.OK, null, 0, 0, false, false, "line1\nline2"));
        Files.writeString(dir.resolve("tools.jsonl"), "{\"ts\":501,\"tool\":\"half",
            StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);

        var list = Files.readAllLines(dir.resolve("tools.jsonl"));
        assertEquals(2, list.size(), "带换行的 reason 必须仍是单行");
        var o = JsonUtils.parseObject(list.get(0));
        assertEquals("", o.getString("resourceClass"));
        assertEquals("", o.getString("sideEffect"));
        assertEquals("line1\nline2", o.getString("reason"));

        // 坏半行跳过
        var items = audit.query(new ToolAuditFilter(null, null, null, null, null, 10));
        assertEquals(1, items.size());

        // since/until 含边界
        assertEquals(1, audit.query(new ToolAuditFilter(null, null, null, 500L, 500L, 10)).size());
        assertEquals(0, audit.query(new ToolAuditFilter(null, null, null, 501L, null, 10)).size());
        assertEquals(1, audit.query(new ToolAuditFilter(null, null, "ok", null, null, 10)).size());
    }

    // ── 查询 API / 鉴权 ───────────────────────────────────────

    private record Captured(int status, Map<String, Object> body) { }

    @SuppressWarnings("unchecked")
    private static HttpExchange exchange(String remote, String authHeader,
                                         Map<String, String> params, Captured[] out) {
        return (HttpExchange) Proxy.newProxyInstance(
            HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "remoteAddress": return remote;
                    case "path": return "/api/audit/tools";
                    case "header":
                        String name = String.valueOf(args[0]);
                        return "Authorization".equalsIgnoreCase(name) && authHeader != null
                            ? Optional.of(authHeader) : Optional.empty();
                    case "queryParam":
                        return Optional.ofNullable(params.get(String.valueOf(args[0])));
                    case "sendJson":
                        out[0] = new Captured((Integer) args[0], (Map<String, Object>) args[1]);
                        return null;
                    case "toString": return "fake-exchange";
                    case "hashCode": return 1;
                    case "equals": return proxy == args[0];
                    default:
                        Class<?> rt = method.getReturnType();
                        if (!rt.isPrimitive()) return null;
                        if (rt == boolean.class) return false;
                        if (rt == int.class) return 0;
                        if (rt == long.class) return 0L;
                        return null;
                }
            });
    }

    private Captured callFiltered(ToolAuditHandlers.QueryTools handler, String remote,
                                  String authHeader, Map<String, String> params) throws Exception {
        var cap = new Captured[1];
        new ApiAuthFilter(new AdminAuth("tok")).doFilter(
            exchange(remote, authHeader, params, cap), handler::handle);
        assertNotNull(cap[0], "filter/handler 没有写响应");
        return cap[0];
    }

    private Captured call(ToolAuditHandlers.QueryTools handler, String remote,
                          String auth, Map<String, String> params) throws Exception {
        var cap = new Captured[1];
        handler.handle(exchange(remote, auth, params, cap));
        assertNotNull(cap[0], "handler 没有写响应");
        return cap[0];
    }

    @Test
    void queryApiAuthParamsFiltersAndLimit() throws Exception {
        var audit = audit(10_000_000, 2);
        audit.emit(event(100, "a", ToolAuditEvent.Status.OK, "s1"));
        audit.emit(event(200, "b", ToolAuditEvent.Status.DENIED, "s1"));
        audit.emit(event(300, "a", ToolAuditEvent.Status.FAILED, "s2"));

        var handler = new ToolAuditHandlers.QueryTools(audit, new AdminAuth("tok"));

        // loopback 免 token
        var loop = call(handler, "127.0.0.1", null, Map.of());
        assertEquals(200, loop.status());
        assertEquals(3, loop.body().get("count"));
        assertEquals(3, ((List<?>) loop.body().get("items")).size());

        // 鉴权唯一入口是 ApiAuthFilter（handler 不再重复 require）：非 loopback 401/200
        assertEquals(401, callFiltered(handler, "10.0.0.8", null, Map.of()).status());
        assertEquals(401, callFiltered(handler, "10.0.0.8", "Bearer wrong", Map.of()).status());
        assertEquals(200, callFiltered(handler, "10.0.0.8", "Bearer tok", Map.of()).status());

        // 过滤 + limit + 倒序
        var filtered = call(handler, "127.0.0.1", null,
            Map.of("tool", "a", "limit", "1"));
        assertEquals(200, filtered.status());
        assertEquals(1, filtered.body().get("count"));
        var item = (Map<?, ?>) ((List<?>) filtered.body().get("items")).get(0);
        assertEquals("a", item.get("tool"));
        assertEquals(300L, ((Number) item.get("ts")).longValue(), "最新命中优先");

        // status 过滤大小写不敏感
        assertEquals(1, call(handler, "127.0.0.1", null,
            Map.of("status", "denied")).body().get("count"));
        // since/until 支持 epoch
        assertEquals(2, call(handler, "127.0.0.1", null,
            Map.of("since", "150")).body().get("count"));

        // limit 非整数 → 400
        assertEquals(400, call(handler, "127.0.0.1", null,
            Map.of("limit", "abc")).status());
    }

    @Test
    void queryApiIsoTimeAndLimitClamp() throws Exception {
        var audit = audit(10_000_000, 2);
        audit.emit(event(1_700_000_000_000L, "a", ToolAuditEvent.Status.OK, "s"));
        var handler = new ToolAuditHandlers.QueryTools(audit, new AdminAuth((String) null));

        var iso = call(handler, "127.0.0.1", null,
            Map.of("since", "2023-11-14T00:00:00Z"));
        assertEquals(200, iso.status());
        assertEquals(1, iso.body().get("count"));

        var clamped = call(handler, "127.0.0.1", null, Map.of("limit", "0"));
        assertEquals(1, clamped.body().get("count"), "limit 0 钳到 1（且只有 1 条）");
        assertEquals(1, ((List<?>) clamped.body().get("items")).size());
    }
}
