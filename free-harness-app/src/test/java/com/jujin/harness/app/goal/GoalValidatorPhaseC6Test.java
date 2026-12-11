package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.ProgramTask;
import com.jujin.harness.app.goal.validate.GoalValidationService;
import com.jujin.harness.app.goal.validate.GoalValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C6 补充契约（GoalValidationTest/GoalStoreValidationTest/GoalUpdateValidationTest/
 * GoalValidationServiceTest/CommandGoalValidatorTest 之外的边界）：
 * 目标级关闭、inconclusive、非 achieved 不跑、symlink 逃逸、全局并发、
 * ability 级单飞、auto 停滞联动、配置不改 version、坏数据回落。
 */
class GoalValidatorPhaseC6Test {

    @TempDir
    Path dir;

    private static final String SID = "s1";

    private GoalStore store(String sid) {
        var store = new GoalStore(dir);
        store.create(sid, "目标", "验收");
        return store;
    }

    private GoalStore enabled(GoalStore store, String sid) {
        store.updateValidation(sid, v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        return store;
    }

    private GoalValidationService service(GoalStore store, boolean global,
                                          GoalValidator validator, int concurrency) {
        return new GoalValidationService(store, validator, global, dir.toString(), concurrency);
    }

    private GoalAbility ability(GoalStore store, GoalValidationService service) {
        return new GoalAbility(store, null, service);
    }

    private static Ability.Bindings bindings() {
        return Ability.Bindings.of(Map.of("sessionId", SID));
    }

    private static ToolDef tool(GoalAbility ability, String name) {
        return ability.tools(bindings()).stream().filter(t -> t.name().equals(name))
            .findFirst().orElseThrow(() -> new AssertionError("缺少工具 " + name));
    }

    private static JsonObject json(String raw) {
        return JsonUtils.parseObject(raw);
    }

    // ── 双层开关 / achieved 闸门 ─────────────────────────────────

    @Test
    void globalOnTargetOffSkipsValidationAndAllowsAchieved() throws Exception {
        var store = store(SID);   // validation 默认 disabled
        var calls = new AtomicInteger();
        var svc = service(store, true, (k, cwd, root, t) -> {
            calls.incrementAndGet();
            return new GoalValidator.Result(false, false, "不应执行", 1);
        }, 1);
        var ability = ability(store, svc);

        var reply = tool(ability, "goal_update")
            .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}"));

        assertTrue(reply.ok(), reply.text());
        assertEquals(0, calls.get(), "目标级关闭时命令不得执行");
        assertEquals(GoalStatus.ACHIEVED, store.get(SID).status());
        assertEquals(2L, store.get(SID).version());
    }

    @Test
    void inconclusiveValidatorExceptionKeepsStatusAndVersion() throws Exception {
        var store = enabled(store(SID), SID);
        var svc = service(store, true, (k, cwd, root, t) -> {
            throw new IllegalStateException("validator exploded");
        }, 1);
        var ability = ability(store, svc);

        var reply = tool(ability, "goal_update")
            .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}"));

        assertFalse(reply.ok(), "异常必须 fail-closed");
        assertTrue(reply.text().contains("验证未通过"), reply.text());
        assertTrue(reply.text().contains("验证器异常"), reply.text());
        var goal = store.get(SID);
        assertEquals(GoalStatus.PURSUING, goal.status());
        assertEquals(1L, goal.version(), "inconclusive 不得涨 version");
        assertEquals(GoalValidation.STATUS_FAILED, store.getValidation(SID).lastStatus());
    }

    @Test
    void nonAchievedUpdateDoesNotInvokeValidator() throws Exception {
        var store = enabled(store(SID), SID);
        var calls = new AtomicInteger();
        var ability = ability(store, service(store, true, (k, cwd, root, t) -> {
            calls.incrementAndGet();
            return new GoalValidator.Result(true, false, "ok", 1);
        }, 1));

        var reply = tool(ability, "goal_update")
            .executeReply(JsonUtils.parseObject("{\"progress\":\"做到一半\"}"));

        assertTrue(reply.ok(), reply.text());
        assertEquals(0, calls.get(), "非 achieved 更新不跑验证");
        var goal = store.get(SID);
        assertEquals("做到一半", goal.progress());
        assertEquals(2L, goal.version());
    }

    @Test
    void symlinkCwdEscapeFailsClosedWithoutRunning() throws Exception {
        var outside = Files.createTempDirectory("goal-outside");
        try {
            var link = dir.resolve("link");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
                return;   // 平台不支持 symlink：本环境跳过（Unix/macOS 正常执行）
            }
            var store = store(SID);
            store.updateValidation(SID, v -> v.withConfig(true,
                GoalValidation.Kind.TEST, "link", 30));
            var calls = new AtomicInteger();
            var svc = service(store, true, (k, cwd, root, t) -> {
                calls.incrementAndGet();
                return new GoalValidator.Result(true, false, "ok", 1);
            }, 1);

            var outcome = svc.verify(SID, store.get(SID));

            assertFalse(outcome.ok(), "symlink 指向根外必须拒绝");
            assertTrue(outcome.detail().contains("cwd"), outcome.detail());
            assertEquals(0, calls.get());
        } finally {
            try (var paths = Files.list(outside)) {
                paths.forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
            }
            Files.deleteIfExists(outside);
        }
    }

    // ── 并发 / 单飞 ──────────────────────────────────────────────

    private record ConcurrencyProbe(AtomicInteger inFlight, AtomicInteger maxInFlight) { }

    private static GoalValidator blocking(CountDownLatch entered, CountDownLatch release,
                                          ConcurrencyProbe probe) {
        return (kind, cwd, root, timeout) -> {
            int now = probe.inFlight().incrementAndGet();
            probe.maxInFlight().accumulateAndGet(now, Math::max);
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                probe.inFlight().decrementAndGet();
            }
            return new GoalValidator.Result(true, false, "ok", 1);
        };
    }

    @Test
    void globalConcurrencySerializesDifferentSessions() throws Exception {
        var store = store(SID);
        store.create("s2", "目标2", "");
        enabled(store, SID);
        enabled(store, "s2");

        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var probe = new ConcurrencyProbe(new AtomicInteger(), new AtomicInteger());
        var svc = service(store, true, blocking(entered, release, probe), 1);

        var first = new AtomicReference<GoalValidationService.Outcome>();
        var t1 = new Thread(() -> first.set(svc.verify(SID, store.get(SID))));
        t1.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        var second = new AtomicReference<GoalValidationService.Outcome>();
        var t2 = new Thread(() -> second.set(svc.verify("s2", store.get("s2"))));
        t2.start();
        Thread.sleep(250);
        assertTrue(t2.isAlive(), "全局并发=1 时第二个会话必须等待槽位");
        assertEquals(1, probe.inFlight().get(), "同一时刻只允许一个验证命令");

        release.countDown();
        t1.join(5_000);
        t2.join(5_000);
        assertTrue(first.get().ok(), first.get().detail());
        assertTrue(second.get().ok(), second.get().detail());
        assertEquals(1, probe.maxInFlight().get());
        assertFalse(t1.isAlive() || t2.isAlive());
    }

    @Test
    void concurrentAchievedThroughAbilityRunsOnceAndBumpsVersionOnce() throws Exception {
        var store = enabled(store(SID), SID);
        var calls = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var svc = service(store, true, (k, cwd, root, t) -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new GoalValidator.Result(true, false, "ok", 1);
        }, 1);
        var ability = ability(store, svc);

        var results = new AtomicReference<String>();
        var failure = new AtomicReference<Throwable>();
        var t1 = new Thread(() -> {
            try {
                results.set(tool(ability, "goal_update")
                    .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}")).text());
            } catch (Exception e) {
                failure.set(e);
            }
        });
        t1.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS));

        var second = tool(ability, "goal_update")
            .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}"));
        assertFalse(second.ok(), "验证进行中不得并发达成");
        assertTrue(second.text().contains("仍在运行"), second.text());

        release.countDown();
        t1.join(5_000);
        assertNull(failure.get(), () -> "线程异常: " + failure.get());
        assertEquals(1, calls.get(), "验证只执行一次");
        assertEquals(GoalStatus.ACHIEVED, store.get(SID).status());
        assertEquals(2L, store.get(SID).version(), "只允许一次达成写入");
    }

    // ── 自动推进：验证失败 → stagnant → blocked ─────────────────

    @Test
    void autoAdvanceValidationFailureStagnatesAndBlocks() throws Exception {
        var store = enabled(store(SID), SID);
        var calls = new AtomicInteger();
        var svc = service(store, true, (k, cwd, root, t) -> {
            calls.incrementAndGet();
            return new GoalValidator.Result(false, false, "测试挂了", 1);
        }, 1);
        var ability = ability(store, svc);

        ProgramExecutor executor = task -> {
            var reply = tool(ability, "goal_update")
                .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}"));
            assertFalse(reply.ok(), "验证失败时 goal_update 必须被拒");
            return ProgramResult.success("回合结束");
        };
        var clock = new AtomicLong(1_000L);
        var auto = new GoalAutoService(store, executor, sid -> true, true,
            clock::get, directExecutor());
        var goal = store.get(SID);
        assertTrue(store.setAuto(SID, new GoalAutoState(false, 300_000, 10, 0, 0, 0, 0, 0,
            0, 0, 3, 0, 2, goal.version(), GoalAutoState.STATUS_NEVER, "")
            .enabledNow(clock.get(), goal.version())).ok());

        var task = new ProgramTask("goal-auto", SID, ProgramSource.GOAL,
            "推进", clock.get(), Map.of());
        auto.runClaimed(task);
        assertEquals(GoalStatus.PURSUING, store.get(SID).status());
        assertEquals(1L, store.get(SID).version());
        assertEquals(1, store.getAuto(SID).stagnantRounds());

        auto.runClaimed(task);
        assertEquals(2, calls.get(), "每轮都尝试验证");
        assertEquals(GoalStatus.BLOCKED, store.get(SID).status(), "连续无进展必须 blocked");
        // 验证失败本身不涨 version（第一轮仍 1）；最后一轮 blockGoal 的 BLOCKED 状态
        // 转移合法地 +1，因此这里是 2。
        assertEquals(2L, store.get(SID).version());
        assertFalse(store.getAuto(SID).enabled(), "熔断后自动推进停用");
        assertTrue(store.get(SID).statusReason().contains("无进展"),
            store.get(SID).statusReason());
        auto.stop();
    }

    private static ExecutorService directExecutor() {
        return new AbstractExecutorService() {
            private volatile boolean shutdown;
            @Override public void shutdown() { shutdown = true; }
            @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
            @Override public boolean isShutdown() { return shutdown; }
            @Override public boolean isTerminated() { return shutdown; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    // ── 持久化 / 坏数据 / clear ─────────────────────────────────

    @Test
    void validationConfigDoesNotBumpGoalVersionAndClearCascades() throws Exception {
        var store = store(SID);
        assertEquals(1L, store.get(SID).version());
        store.updateValidation(SID, v -> v.withConfig(true,
            GoalValidation.Kind.BUILD, "sub", 60));
        assertEquals(1L, store.get(SID).version(), "改验证配置不算目标进展");

        var reloaded = new GoalStore(dir);
        assertEquals(1L, reloaded.get(SID).version());
        assertTrue(reloaded.getValidation(SID).enabled());
        assertEquals(GoalValidation.Kind.BUILD, reloaded.getValidation(SID).kind());

        assertTrue(reloaded.clear(SID));
        assertFalse(Files.exists(dir.resolve(SID + ".json")));
        assertFalse(reloaded.getValidation(SID).enabled());

        reloaded.create(SID, "新目标", "");
        assertFalse(reloaded.getValidation(SID).enabled(), "新目标不得继承验证配置");
    }

    @Test
    void badValidationDataFallsBackToDisabled() throws Exception {
        Files.writeString(dir.resolve("bad-kind.json"), "{\"id\":\"g1\",\"sessionId\":\"bad-kind\","
            + "\"objective\":\"x\",\"status\":\"pursuing\","
            + "\"validation\":{\"enabled\":true,\"kind\":\"nope\"}}", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("bad-timeout.json"), "{\"id\":\"g2\",\"sessionId\":\"bad-timeout\","
            + "\"objective\":\"x\",\"status\":\"pursuing\","
            + "\"validation\":{\"enabled\":true,\"kind\":\"test\",\"timeoutSeconds\":5}}",
            StandardCharsets.UTF_8);
        var store = new GoalStore(dir);

        assertFalse(store.getValidation("bad-kind").enabled(), "未知 kind 回落 disabled");
        assertFalse(store.getValidation("bad-timeout").enabled(), "非法 timeout 回落 disabled");
    }

    // ── goal_validate 工具面 ────────────────────────────────────

    @Test
    void disablingValidationIsAllowedEvenWhenGlobalOff() throws Exception {
        var store = store(SID);
        var svc = service(store, false, (k, cwd, root, t) ->
            new GoalValidator.Result(true, false, "ok", 1), 1);
        var ability = ability(store, svc);

        var enable = tool(ability, "goal_validate")
            .executeReply(JsonUtils.parseObject("{\"enabled\":true}"));
        assertFalse(enable.ok());
        assertTrue(enable.text().contains("未全局启用"), enable.text());

        var disable = tool(ability, "goal_validate")
            .executeReply(JsonUtils.parseObject("{\"enabled\":false}"));
        assertTrue(disable.ok(), "全局关闭时仍应允许关闭目标级验证: " + disable.text());
        assertFalse(store.getValidation(SID).enabled());

        var validate = tool(ability, "goal_validate");
        assertTrue(validate.alwaysAsk());
        assertFalse(validate.readOnly());
        assertEquals(5_000L, validate.timeoutMs());
        assertFalse(ability.autoAllow("goal_validate", false));
        assertEquals(List.of("goal_get", "goal_create", "goal_update", "goal_validate",
            "goal_clear", "goal_auto"),
            ability.tools(bindings()).stream().map(ToolDef::name).toList());
    }

    // ── P1 回归：验证期间 clear+recreate 的 CAS ──────────────────

    @Test
    void clearAndRecreateDuringValidationCannotAchieveOrPolluteNewGoal() throws Exception {
        var store = enabled(store(SID), SID);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var svc = service(store, true, (k, cwd, root, t) -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new GoalValidator.Result(true, false, "旧目标验证通过", 1);
        }, 1);
        var ability = ability(store, svc);

        var replyRef = new AtomicReference<com.jujin.harness.agent.tool.ToolReply>();
        var failure = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            try {
                replyRef.set(tool(ability, "goal_update")
                    .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}")));
            } catch (Exception e) {
                failure.set(e);
            }
        });
        thread.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS), "旧目标验证必须已在运行");

        // 验证阻塞期间：清掉旧目标、建新目标（同 session），并给新目标开验证，
        // 这样旧验证结果若被写回会在 lastStatus 上暴露。
        assertTrue(store.clear(SID));
        var created = store.create(SID, "新目标", "新验收");
        assertTrue(created.ok(), created.error());
        String freshId = created.goal().id();
        store.updateValidation(SID, v -> v.withConfig(true,
            GoalValidation.Kind.TEST, ".", 30));
        assertEquals(freshId, store.get(SID).id());

        release.countDown();
        thread.join(5_000);
        assertFalse(thread.isAlive());
        assertNull(failure.get(), () -> "线程异常: " + failure.get());

        var reply = replyRef.get();
        assertFalse(reply.ok(), "旧目标的 goal_update 必须 fail-closed");
        assertTrue(reply.text().contains("目标已被修改或替换"), reply.text());

        var after = store.get(SID);
        assertEquals(freshId, after.id(), "新目标 id 不得被替换");
        assertEquals(GoalStatus.PURSUING, after.status(), "新目标不得被旧验证置 achieved");
        assertEquals(1L, after.version(), "新目标 version 不得被旧写入推进");
        assertEquals(1, calls.get(), "验证只执行一次");

        var validation = store.getValidation(SID);
        assertTrue(validation.enabled());
        assertEquals("", validation.lastStatus(), "旧验证结果不得写入新目标 validation");
        assertEquals("", validation.lastDetail(), validation.lastDetail());
    }

    @Test
    void verifySkipsNonPursuingGoalWithoutRunning() {
        var store = enabled(store(SID), SID);
        store.update(SID, new GoalStore.Patch(GoalStatus.PAUSED, null, null, null, "暂停"));
        var calls = new AtomicInteger();
        var svc = service(store, true, (k, cwd, root, t) -> {
            calls.incrementAndGet();
            return new GoalValidator.Result(true, false, "ok", 1);
        }, 1);

        var outcome = svc.verify(SID, store.get(SID));

        assertFalse(outcome.run(), "非 pursuing 不得运行验证");
        assertTrue(outcome.ok());
        assertEquals(0, calls.get());
        assertTrue(outcome.detail().contains("不是 pursuing"), outcome.detail());
        assertEquals(GoalStatus.PAUSED, store.get(SID).status());
    }

    @Test
    void nullValidatorResultFailsClosed() throws Exception {
        var store = enabled(store(SID), SID);
        var svc = service(store, true, (k, cwd, root, t) -> null, 1);

        var outcome = svc.verify(SID, store.get(SID));
        assertTrue(outcome.run());
        assertFalse(outcome.ok(), "null 结果必须不可判定 → 失败");
        assertEquals(GoalValidation.STATUS_FAILED, outcome.status());
        assertTrue(outcome.detail().contains("没有返回结果"), outcome.detail());
        assertEquals(GoalValidation.STATUS_FAILED, store.getValidation(SID).lastStatus());

        var ability = ability(store, svc);
        var reply = tool(ability, "goal_update")
            .executeReply(JsonUtils.parseObject("{\"status\":\"achieved\"}"));
        assertFalse(reply.ok());
        assertTrue(reply.text().contains("验证未通过"), reply.text());
        assertEquals(GoalStatus.PURSUING, store.get(SID).status());
        assertEquals(1L, store.get(SID).version());
    }

    @Test
    void goalGetReportsValidationAfterConfig() throws Exception {
        var store = store(SID);
        var svc = service(store, true, (k, cwd, root, t) ->
            new GoalValidator.Result(true, false, "ok", 1), 1);
        var ability = ability(store, svc);
        tool(ability, "goal_validate").execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"kind\":\"build\",\"cwd\":\"sub\",\"timeout_seconds\":60}"));

        var body = json(tool(ability, "goal_get").execute(JsonUtils.parseObject("{}")));
        var validation = body.getObject("validation");
        assertTrue(validation.getBoolean("enabled"));
        assertEquals("build", validation.getString("kind"));
        assertEquals("sub", validation.getString("cwd"));
        assertEquals(60, validation.getInt("timeoutSeconds"));
    }
}
