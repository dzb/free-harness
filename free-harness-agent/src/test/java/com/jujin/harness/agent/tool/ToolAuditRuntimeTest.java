package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** D2c-1 审计事件：状态映射/指纹/单条/异常隔离/默认 NOOP。 */
class ToolAuditRuntimeTest {

    private final List<ToolAuditEvent> events = new CopyOnWriteArrayList<>();

    private ToolRuntime runtime(PermissionEngine engine) {
        var rt = new ToolRuntime(engine);
        rt.setAuditSink(events::add);
        return rt;
    }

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

    private static ToolDef tool(String name, boolean readOnly, ToolDef.Executor executor) {
        var b = ToolDef.builder(name).description("d");
        if (readOnly) b.readOnly();
        return b.executor(executor).build();
    }

    @Test
    void successEmitsOneEventWithFingerprintAndNoArgsLeak() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.setSessionId("sess-1");
        var tool = tool("read_ok", true, args -> ToolReply.ok("结果正文"));
        var args = JsonUtils.parseObject("{\"code\":\"600519\",\"secret\":\"VERY_SECRET_VALUE\"}");

        rt.dispatch(face(tool), "read_ok", args);

        assertEquals(1, events.size());
        var e = events.get(0);
        assertEquals("read_ok", e.tool());
        assertEquals("sess-1", e.sessionId());
        assertEquals(ToolAuditEvent.Status.OK, e.status());
        assertEquals(ToolDef.ResourceClass.LIGHT, e.resourceClass());
        assertEquals(ToolDef.SideEffect.READ, e.sideEffect());
        assertEquals("结果正文".length(), e.outputChars());
        assertFalse(e.degraded());
        assertFalse(e.legacy());
        assertTrue(e.auditId().startsWith("ta-"));
        assertEquals(ApprovalScope.fingerprint("read_ok", args.toMap()), e.argsFingerprint());
        assertFalse(e.argsFingerprint().contains("600519"));
        assertFalse(e.reason().contains("600519"));
        assertFalse(e.reason().contains("VERY_SECRET_VALUE"));
    }

    @Test
    void fingerprintIsStableAcrossKeyOrder() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("read_fp", true, args -> "ok");
        rt.dispatch(face(t), "read_fp", JsonUtils.parseObject("{\"a\":1,\"b\":2}"));
        rt.dispatch(face(t), "read_fp", JsonUtils.parseObject("{\"b\":2,\"a\":1}"));

        assertEquals(2, events.size());
        assertEquals(events.get(0).argsFingerprint(), events.get(1).argsFingerprint());
    }

    @Test
    void failureDegradedLegacyAndTimeoutMapped() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var failing = tool("failing", true, args -> { throw new IllegalStateException("boom"); });
        rt.dispatch(face(failing), "failing", JsonUtils.parseObject("{}"));
        assertEquals(ToolAuditEvent.Status.FAILED, events.get(0).status());
        assertNotNull(events.get(0).errorKind());

        var degraded = tool("degraded_t", true, args -> ToolReply.degraded("部分数据", "兜底源"));
        rt.dispatch(face(degraded), "degraded_t", JsonUtils.parseObject("{}"));
        var deg = events.get(1);
        assertEquals(ToolAuditEvent.Status.OK, deg.status());
        assertTrue(deg.degraded());

        var legacy = tool("legacy_t", true, args -> "旧字符串");
        rt.dispatch(face(legacy), "legacy_t", JsonUtils.parseObject("{}"));
        assertTrue(events.get(2).legacy());

        var slow = ToolDef.builder("slow_audit").description("d").readOnly().timeoutMs(100)
            .executor(args -> {
                try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return "late";
            }).build();
        rt.dispatch(face(slow), "slow_audit", JsonUtils.parseObject("{}"));
        var timeout = events.get(3);
        assertEquals(ToolAuditEvent.Status.TIMEOUT, timeout.status());
        assertEquals("timeout", timeout.errorKind());
    }

    @Test
    void resourceBusyAudited() {
        var release = new CountDownLatch(1);
        var rt = new ToolRuntime(new PermissionEngine(List.of(
            PermissionEngine.Rule.of("allow-busy", "busy_tool",
                PermissionEngine.Decision.ALLOW, 10, "t")), PermissionEngine.Decision.ALLOW), 50);
        rt.setAuditSink(events::add);
        var def = ToolDef.builder("busy_tool").description("d").readOnly().heavy()
            .maxConcurrent(1)
            .executor(args -> {
                try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "done";
            }).build();
        var first = new AtomicReference<String>();
        var t = Thread.ofVirtual().start(() -> first.set(rt.dispatch(face(def), "busy_tool",
            JsonUtils.parseObject("{}"))));
        try { Thread.sleep(100); } catch (InterruptedException ignored) { }
        String busy = rt.dispatch(face(def), "busy_tool", JsonUtils.parseObject("{}"));
        assertTrue(busy.contains("工具资源繁忙"), busy);
        release.countDown();
        try { t.join(3_000); } catch (InterruptedException ignored) { }

        var busyEvent = events.stream()
            .filter(e -> e.status() == ToolAuditEvent.Status.RESOURCE_BUSY).findFirst().orElseThrow();
        assertEquals("resource_busy", busyEvent.errorKind());
        assertEquals(2, events.size(), "两次调用各一条");
    }

    @Test
    void askDenyAndPreDecisionDenyMapped() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.dispatch(face(tool("write_ask", false, args -> "ran")), "write_ask",
            JsonUtils.parseObject("{}"));
        assertEquals(ToolAuditEvent.Status.APPROVAL_REQUIRED, events.get(0).status());

        var denyEngine = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("no", "write_deny", PermissionEngine.Decision.DENY, 1, "禁用")),
            PermissionEngine.Decision.ALLOW);
        var denyRt = runtime(denyEngine);
        denyRt.dispatch(face(tool("write_deny", false, args -> "ran")), "write_deny",
            JsonUtils.parseObject("{}"));
        assertEquals(ToolAuditEvent.Status.DENIED, events.get(1).status());
        assertTrue(events.get(1).reason().contains("禁用"), events.get(1).reason());

        var pre = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        pre.dispatch(face(tool("pre_deny", true, args -> "ran")), "pre_deny",
            JsonUtils.parseObject("{}"), false, PermissionEngine.Decision.DENY);
        assertEquals(ToolAuditEvent.Status.DENIED, events.get(2).status());
    }

    @Test
    void unknownToolAndCancelledMapped() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.dispatch(face(tool("known_t", true, args -> "ok")), "missing_tool",
            JsonUtils.parseObject("{}"));
        var unknown = events.get(0);
        assertEquals(ToolAuditEvent.Status.FAILED, unknown.status());
        assertEquals("invalid_argument", unknown.errorKind());

        var started = new CountDownLatch(1);
        var slow = ToolDef.builder("slow_cancel").description("d").readOnly().timeoutMs(5_000)
            .executor(args -> {
                started.countDown();
                try { Thread.sleep(3_000); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "late";
            }).build();
        var thrown = new AtomicReference<Throwable>();
        Thread caller = Thread.ofVirtual().unstarted(() -> {
            try {
                rt.dispatch(face(slow), "slow_cancel", JsonUtils.parseObject("{}"));
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        caller.start();
        try { started.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        caller.interrupt();
        try { caller.join(3_000); } catch (InterruptedException ignored) { }
        assertTrue(thrown.get() instanceof ToolRuntime.CancelledException,
            String.valueOf(thrown.get()));
        assertTrue(events.stream().anyMatch(e -> e.status() == ToolAuditEvent.Status.CANCELLED));
    }

    @Test
    void sinkExceptionDoesNotAffectExecution() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.setAuditSink(e -> { throw new IllegalStateException("sink boom"); });
        assertEquals("ok", rt.dispatch(face(tool("safe_t", true, args -> "ok")), "safe_t",
            JsonUtils.parseObject("{}")));
    }

    @Test
    void defaultSinkIsNoop() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(),
            PermissionEngine.Decision.ALLOW));
        assertEquals("ok", rt.dispatch(face(tool("noop_t", true, args -> "ok")), "noop_t",
            JsonUtils.parseObject("{}")));
    }

    @Test
    void retryEmitsOnlyFinalEvent() {
        var calls = new AtomicInteger();
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var flaky = tool("flaky_t", true, args -> {
            if (calls.incrementAndGet() == 1) {
                return ToolReply.error("网络问题", ToolErrorKind.NETWORK);
            }
            return "ok";
        });

        rt.dispatch(face(flaky), "flaky_t", JsonUtils.parseObject("{}"));

        assertEquals(2, calls.get(), "只读工具应重试一次");
        assertEquals(1, events.size(), "重试只记最终一条");
        assertEquals(ToolAuditEvent.Status.OK, events.get(0).status());
    }
}
