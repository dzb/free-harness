package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.agent.ability.AgentSpec;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2c-1 补充契约（ToolAuditRuntimeTest 之外）：
 * 重试只一条、无 session 为空、fingerprint 不含原文、PendingApproval/取消/守卫 abort 审计、
 * 未知工具字段、sink 全分支异常隔离、null sink 等价 NOOP。
 */
class ToolAuditPhaseD2c1Test {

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
        var owners = new LinkedHashMap<String, Ability>();
        for (var t : tools) owners.put(t.name(), OWNER);
        return new ToolFace(AgentSpec.of("ag", "A", List.of()),
            List.of(tools), List.of(OWNER), Map.copyOf(owners));
    }

    private static ToolDef tool(String name, boolean readOnly, ToolDef.Executor executor) {
        var b = ToolDef.builder(name).description("d");
        if (readOnly) b.readOnly();
        return b.executor(executor).build();
    }

    @Test
    void retryEmitsExactlyOneEvent() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var attempts = new AtomicInteger();
        var flaky = tool("flaky_read", true, args -> {
            if (attempts.incrementAndGet() == 1)
                return ToolReply.error("network down", ToolErrorKind.NETWORK);
            return ToolReply.ok("recovered");
        });

        assertEquals("recovered", rt.dispatch(face(flaky), "flaky_read",
            JsonUtils.parseObject("{}")));

        assertEquals(2, attempts.get(), "只读工具应重试一次");
        assertEquals(1, events.size(), "一次逻辑调用只发一条审计事件");
        assertEquals(ToolAuditEvent.Status.OK, events.get(0).status());
    }

    @Test
    void noSessionIsEmptyAndNullSinkIsNoop() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("nosess", true, args -> "ok");
        rt.dispatch(face(t), "nosess", JsonUtils.parseObject("{}"));
        assertEquals("", events.get(0).sessionId(), "无 session 必须为空");

        rt.setAuditSink(null);
        assertEquals("ok", rt.dispatch(face(t), "nosess", JsonUtils.parseObject("{}")),
            "null sink 等价 NOOP");
        assertDoesNotThrow(() -> rt.clearSessionId());
    }

    @Test
    void fingerprintStableAndNoRawArgsLeak() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("fp_tool", true, args -> "ok");

        rt.dispatch(face(t), "fp_tool", JsonUtils.parseObject(
            "{\"outer\":{\"b\":2,\"a\":1},\"secret\":\"TOPSECRET-123\"}"));
        rt.dispatch(face(t), "fp_tool", JsonUtils.parseObject(
            "{\"secret\":\"TOPSECRET-123\",\"outer\":{\"a\":1,\"b\":2}}"));

        assertEquals(2, events.size());
        assertEquals(events.get(0).argsFingerprint(), events.get(1).argsFingerprint(),
            "嵌套键序不同必须同指纹");
        for (var e : events) {
            assertFalse(e.argsFingerprint().contains("TOPSECRET"), e.argsFingerprint());
            assertFalse(e.toString().contains("TOPSECRET"), e.toString());
        }

        rt.dispatch(face(t), "fp_tool", JsonUtils.parseObject("{\"arr\":[1,2]}"));
        rt.dispatch(face(t), "fp_tool", JsonUtils.parseObject("{\"arr\":[2,1]}"));
        assertNotEquals(events.get(2).argsFingerprint(), events.get(3).argsFingerprint(),
            "数组顺序是语义的一部分");
    }

    @Test
    void pendingApprovalExceptionStillEmitsOneAskEvent() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var write = tool("need_ask", false, args -> "ran");

        assertThrows(ToolRuntime.PendingApprovalException.class,
            () -> rt.dispatch(face(write), "need_ask", JsonUtils.parseObject("{}"), true));

        assertEquals(1, events.size());
        assertEquals(ToolAuditEvent.Status.APPROVAL_REQUIRED, events.get(0).status());
    }

    @Test
    void cancelledCallKeepsExceptionAndAuditsOnce() throws Exception {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var started = new CountDownLatch(1);
        var slow = ToolDef.builder("slow_c").description("d").readOnly().timeoutMs(5_000)
            .executor(args -> {
                started.countDown();
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "late";
            }).build();

        var thrown = new AtomicReference<Throwable>();
        var caller = Thread.ofVirtual().unstarted(() -> {
            rt.setSessionId("sess-c");   // ThreadLocal：必须在执行线程设置
            try {
                rt.dispatch(face(slow), "slow_c", JsonUtils.parseObject("{}"));
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        caller.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(3_000);

        assertTrue(thrown.get() instanceof ToolRuntime.CancelledException,
            String.valueOf(thrown.get()));
        assertEquals(1, events.size());
        assertEquals(ToolAuditEvent.Status.CANCELLED, events.get(0).status());
        assertEquals("sess-c", events.get(0).sessionId());
    }

    @Test
    void guardAbortedDispatchIsAuditedAsCancelled() throws Exception {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("after_abort", true, args -> "ok");
        try (var scope = rt.beginRun()) {
            for (int i = 0; i < 40; i++) {
                try { rt.dispatch(face(t), "after_abort", JsonUtils.parseObject("{}")); }
                catch (ToolRuntime.AbortedException e) { break; }
            }
            int before = events.size();
            String out = rt.dispatch(face(t), "after_abort", JsonUtils.parseObject("{}"));
            assertTrue(out.contains("守卫终止"), out);
            assertEquals(before + 1, events.size());
            var e = events.get(events.size() - 1);
            assertEquals(ToolAuditEvent.Status.CANCELLED, e.status());
            assertEquals("guard_aborted", e.reason());
        }
    }

    @Test
    void unknownToolEventHasNoClassification() {
        var rt = runtime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.dispatch(face(tool("known", true, args -> "ok")), "missing",
            JsonUtils.parseObject("{\"secret\":\"S3CRET\"}"));

        assertEquals(1, events.size());
        var e = events.get(0);
        assertEquals(ToolAuditEvent.Status.FAILED, e.status());
        assertEquals("invalid_argument", e.errorKind());
        assertNull(e.resourceClass());
        assertNull(e.sideEffect());
        assertEquals("", e.sessionId());
        assertFalse(e.toString().contains("S3CRET"));
    }

    @Test
    void sinkFailureDoesNotChangeAnyBranch() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        rt.setAuditSink(e -> { throw new IllegalStateException("boom"); });
        var ok = tool("safe", true, args -> "ok");
        var ask = tool("write_safe", false, args -> "ran");

        assertEquals("ok", rt.dispatch(face(ok), "safe", JsonUtils.parseObject("{}")));
        String askOut = rt.dispatch(face(ask), "write_safe", JsonUtils.parseObject("{}"));
        assertTrue(askOut.contains("待人工审批"), askOut);
        String unknown = rt.dispatch(face(ok), "missing", JsonUtils.parseObject("{}"));
        assertTrue(unknown.contains("Unknown tool"), unknown);
    }
}
