package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.agent.ability.AgentSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** D2b-1：全局/会话并发预算、排队超时、中断、弃置 worker 许可、输出上限。 */
class ToolRuntimeResourcesTest {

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

    /** HEAVY 默认 ASK（D2a-2）：测试用显式用户 ALLOW 放行指定工具。 */
    private static ToolRuntime runtime(long waitMs, String... allowedTools) {
        var rules = new java.util.ArrayList<PermissionEngine.Rule>();
        for (String n : allowedTools) {
            rules.add(PermissionEngine.Rule.of("allow-" + n, n,
                PermissionEngine.Decision.ALLOW, 10, "test allow"));
        }
        return new ToolRuntime(new PermissionEngine(rules, PermissionEngine.Decision.ALLOW),
            waitMs);
    }

    private static ToolDef blockingHeavy(String name, int maxConcurrent, CountDownLatch release,
                                         AtomicInteger active, AtomicInteger peak) {
        return ToolDef.builder(name).description("d").readOnly().heavy()
            .maxConcurrent(maxConcurrent)
            .executor(args -> {
                int now = active.incrementAndGet();
                peak.accumulateAndGet(now, Math::max);
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    active.decrementAndGet();
                }
                return "done:" + name;
            })
            .build();
    }

    private static Thread dispatchAsync(ToolRuntime rt, ToolFace f, String name,
                                        java.util.concurrent.atomic.AtomicReference<String> out) {
        return Thread.ofVirtual().start(() -> out.set(rt.dispatch(f, name,
            JsonUtils.parseObject("{}"))));
    }

    @Test
    void heavyDefaultsToOneGlobalPermit() {
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var def = blockingHeavy("heavy_a", 0, release, active, peak);
        assertEquals(1, def.maxConcurrent());

        var rt = runtime(5_000, "heavy_a");
        var out1 = new java.util.concurrent.atomic.AtomicReference<String>();
        var out2 = new java.util.concurrent.atomic.AtomicReference<String>();
        var t1 = dispatchAsync(rt, face(def), "heavy_a", out1);
        waitUntil(() -> active.get() == 1);
        var t2 = dispatchAsync(rt, face(def), "heavy_a", out2);
        sleep(150);
        assertEquals(1, active.get(), "全局并发必须为 1");
        assertEquals(1, peak.get());

        release.countDown();
        join(t1);
        join(t2);
        assertEquals("done:heavy_a", out1.get());
        assertEquals("done:heavy_a", out2.get());
    }

    @Test
    void differentSessionsShareGlobalPermit() {
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var def = blockingHeavy("heavy_b", 1, release, active, new AtomicInteger());
        var rt = runtime(5_000, "heavy_b");
        var f = face(def);
        var out1 = new java.util.concurrent.atomic.AtomicReference<String>();

        var t1 = Thread.ofVirtual().start(() -> {
            rt.setSessionId("s1");
            out1.set(rt.dispatch(f, "heavy_b", JsonUtils.parseObject("{}")));
            rt.clearSessionId();
        });
        waitUntil(() -> active.get() == 1);
        var out2 = new java.util.concurrent.atomic.AtomicReference<String>();
        var t2 = Thread.ofVirtual().start(() -> {
            rt.setSessionId("s2");
            out2.set(rt.dispatch(f, "heavy_b", JsonUtils.parseObject("{}")));
            rt.clearSessionId();
        });
        sleep(150);
        assertEquals(1, active.get(), "不同会话共享同一工具全局并发");
        release.countDown();
        join(t1);
        join(t2);
        assertEquals("done:heavy_b", out1.get());
        assertEquals("done:heavy_b", out2.get());
    }

    @Test
    void sessionPermitSerializesSameSession() {
        var release = new CountDownLatch(1);
        var active = new AtomicInteger();
        var def = blockingHeavy("heavy_c", 2, release, active, new AtomicInteger());
        var rt = runtime(5_000, "heavy_c");
        var f = face(def);

        var out1 = new java.util.concurrent.atomic.AtomicReference<String>();
        var out2 = new java.util.concurrent.atomic.AtomicReference<String>();
        Thread t1 = Thread.ofVirtual().unstarted(() -> {
            rt.setSessionId("s1");
            out1.set(rt.dispatch(f, "heavy_c", JsonUtils.parseObject("{}")));
            rt.clearSessionId();
        });
        Thread t2 = Thread.ofVirtual().unstarted(() -> {
            rt.setSessionId("s1");
            out2.set(rt.dispatch(f, "heavy_c", JsonUtils.parseObject("{}")));
            rt.clearSessionId();
        });
        t1.start();
        waitUntil(() -> active.get() == 1);
        t2.start();
        sleep(150);
        assertEquals(1, active.get(), "同会话同工具默认串行");

        release.countDown();
        join(t1);
        join(t2);
        assertEquals("done:heavy_c", out1.get());
        assertEquals("done:heavy_c", out2.get());
    }

    @Test
    void noSessionUsesOnlyGlobalPermit() {
        var release = new CountDownLatch(1);
        var def = blockingHeavy("heavy_d", 1, release, new AtomicInteger(), new AtomicInteger());
        var rt = runtime(5_000, "heavy_d");
        var f = face(def);
        var out1 = new java.util.concurrent.atomic.AtomicReference<String>();
        var t1 = dispatchAsync(rt, f, "heavy_d", out1);
        release.countDown();
        join(t1);
        assertEquals("done:heavy_d", out1.get());
    }

    @Test
    void waitTimeoutReturnsResourceBusy() {
        var release = new CountDownLatch(1);
        var def = blockingHeavy("heavy_e", 1, release, new AtomicInteger(),
            new AtomicInteger());
        var rt = runtime(100, "heavy_e");
        var f = face(def);
        var out1 = new java.util.concurrent.atomic.AtomicReference<String>();
        var t1 = dispatchAsync(rt, f, "heavy_e", out1);
        sleep(100);

        String busy = rt.dispatch(f, "heavy_e", JsonUtils.parseObject("{}"));

        assertTrue(busy.contains("工具资源繁忙"), busy);
        release.countDown();
        join(t1);
    }

    @Test
    void interruptedWaitIsCancelled() {
        var release = new CountDownLatch(1);
        var def = blockingHeavy("heavy_f", 1, release, new AtomicInteger(),
            new AtomicInteger());
        var rt = runtime(5_000, "heavy_f");
        var f = face(def);
        var out1 = new java.util.concurrent.atomic.AtomicReference<String>();
        var t1 = dispatchAsync(rt, f, "heavy_f", out1);
        sleep(100);

        Thread waiting = Thread.ofVirtual().unstarted(() -> {
            Thread.currentThread().interrupt();
            try {
                rt.dispatch(f, "heavy_f", JsonUtils.parseObject("{}"));
                fail("应抛出 CancelledException");
            } catch (ToolRuntime.CancelledException expected) {
                // ok
            }
        });
        waiting.start();
        join(waiting);
        release.countDown();
        join(t1);
    }

    @Test
    void abandonedWorkerKeepsPermitUntilItExits() {
        var release = new CountDownLatch(1);
        var def = ToolDef.builder("heavy_g").description("d").readOnly().heavy()
            .maxConcurrent(1)
            .timeoutMs(100)
            .executor(args -> {
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "late";
            })
            .build();
        var rt = runtime(100, "heavy_g");
        var f = face(def);

        String timedOut = rt.dispatch(f, "heavy_g", JsonUtils.parseObject("{}"));
        assertTrue(timedOut.contains("超时"), timedOut);
        String busy = rt.dispatch(f, "heavy_g", JsonUtils.parseObject("{}"));
        assertTrue(busy.contains("工具资源繁忙"), "弃置 worker 未结束前不得提前释放许可: " + busy);

        release.countDown();
        waitUntil(() -> rt.dispatch(f, "heavy_g", JsonUtils.parseObject("{}"))
            .contains("late"));
    }

    @Test
    void truncatingErrorDoesNotBecomeDegradedSuccess() {
        var def = ToolDef.builder("cap_err").description("d").readOnly()
            .maxOutputChars(50)
            .executor(args -> ToolReply.error("E".repeat(500), ToolErrorKind.UPSTREAM))
            .build();
        var rt = runtime(1_000, "cap_err");

        var r = rt.dispatchWithVerdict(face(def), "cap_err", JsonUtils.parseObject("{}"));

        assertFalse(r.reply().ok(), "截断错误仍必须是错误: " + r.output());
        assertEquals(ToolErrorKind.UPSTREAM, r.reply().errorKind());
        assertFalse(r.reply().degraded(), "错误不能被标成 degraded 成功");
        assertTrue(r.output().contains("输出上限 50"), r.output());
    }

    @Test
    void maxOutputCharsTruncatesAsDegraded() {
        var def = ToolDef.builder("cap").description("d").readOnly()
            .maxOutputChars(50)
            .executor(args -> "x".repeat(500))
            .build();
        var rt = runtime(1_000, "cap");

        var r = rt.dispatchWithVerdict(face(def), "cap", JsonUtils.parseObject("{}"));

        assertTrue(r.reply().degraded(), "截断必须标记 degraded");
        assertTrue(r.output().length() < 200, r.output());
        assertTrue(r.output().contains("输出上限 50"), r.output());
        Object reason = r.reply().meta().get("degradedReason");
        assertNotNull(reason);
        assertTrue(String.valueOf(reason).contains("50"));
    }

    @Test
    void legacySingleArgConstructorStillWorks() {
        var def = ToolDef.builder("plain").description("d").readOnly()
            .executor(args -> "ok").build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        assertEquals("ok", rt.dispatch(face(def), "plain", JsonUtils.parseObject("{}")));
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond) {
        long end = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < end && !cond.getAsBoolean()) sleep(10);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(Thread t) {
        try {
            t.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void snapshotCountsAcquiredBusyAndAbandoned() {
        var release = new CountDownLatch(1);
        var def = blockingHeavy("heavy_h", 1, release, new AtomicInteger(),
            new AtomicInteger());
        var rt = runtime(100, "heavy_h");
        rt.resetResourceCounters();
        var out = new java.util.concurrent.atomic.AtomicReference<String>();
        var t = dispatchAsync(rt, face(def), "heavy_h", out);
        waitUntil(() -> ((Number) rt.snapshot().get("acquired")).longValue() >= 1);

        String busy = rt.dispatch(face(def), "heavy_h", JsonUtils.parseObject("{}"));
        assertTrue(busy.contains("工具资源繁忙"), busy);
        var snap = rt.snapshot();
        assertEquals(1L, ((Number) snap.get("acquired")).longValue());
        assertEquals(1L, ((Number) snap.get("busy")).longValue());
        assertEquals(1L, ((Number) snap.get("active")).longValue());

        release.countDown();
        join(t);
        waitUntil(() -> ((Number) rt.snapshot().get("active")).longValue() == 0);
        assertEquals(0L, ((Number) rt.snapshot().get("active")).longValue());
    }

    @Test
    void abandonedCounterSurvivesWorkerExit() {
        var release = new CountDownLatch(1);
        var def = ToolDef.builder("heavy_i").description("d").readOnly().heavy()
            .maxConcurrent(1).timeoutMs(100)
            .executor(args -> {
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "late";
            })
            .build();
        var rt = runtime(100, "heavy_i");
        rt.resetResourceCounters();

        rt.dispatch(face(def), "heavy_i", JsonUtils.parseObject("{}"));
        assertEquals(1L, ((Number) rt.snapshot().get("abandoned")).longValue());

        release.countDown();
        waitUntil(() -> ((Number) rt.snapshot().get("active")).longValue() == 0);
        assertEquals(1L, ((Number) rt.snapshot().get("abandoned")).longValue(),
            "累计 abandoned 不随 worker 结束清零");
    }
}
