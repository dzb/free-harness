package com.jujin.harness.app.goal;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.loop.LoopService;
import com.jujin.harness.app.chat.loop.LoopTask;
import com.jujin.harness.app.chat.loop.LoopTaskStore;
import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import com.jujin.harness.app.chat.session.ChatSessionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 5 补充契约（开发者 GoalAuto*Test 之外的边界）：
 * 状态边界/部分 JSON 回落、同文件持久化与 version 语义、确定性写失败回滚、
 * 预算耗尽是否多跑一轮、SKIPPED/WAITING 的 scheduler 残留、删除/暂停不复活、
 * stop 后在途 finish、独立 scheduler 与 LoopService 隔离、goal_auto 边界与工具面 76。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class GoalAutoPhase5Test {

    private static final long NOW = 1_700_000_000_000L;

    // ── GoalAutoState ───────────────────────────────────────────────

    private static GoalAutoState state(boolean enabled, long intervalMs, int maxRounds,
                                       int roundsUsed, long maxDurationMs, long startedAt,
                                       long deadlineAt, long nextRunAt, long lastGoalVersion) {
        return new GoalAutoState(enabled, intervalMs, maxRounds, roundsUsed, maxDurationMs,
            startedAt, deadlineAt, nextRunAt, 0, 0, 3, 0, 3, lastGoalVersion,
            GoalAutoState.STATUS_NEVER, "");
    }

    @Test
    void boundaryValuesAndZeroDurationAreAccepted() {
        assertDoesNotThrow(() -> state(true, 60_000, 1, 0, 0, 0, 0, 0, 1));
        assertDoesNotThrow(() -> state(true, 1440 * 60_000L, 100, 0, 0, 0, 0, 0, 1));

        var unlimited = new GoalAutoState(false, 60_000, 10, 0, 0, 0, 0, 0, 0,
            0, 3, 0, 3, 1, GoalAutoState.STATUS_NEVER, "").enabledNow(NOW, 1L);
        assertEquals(0, unlimited.deadlineAt(), "maxDuration=0 不设 deadline");
        assertFalse(unlimited.durationExhausted(Long.MAX_VALUE), "0 时长永不到期");

        var retuned = unlimited.withPolicy(60_000, 10, 0, NOW + 10);
        assertEquals(0, retuned.deadlineAt(), "改策略为 0 时长也要清 deadline");
    }

    @Test
    void partialJsonFallsBackToDefaults() {
        var empty = GoalAutoState.fromJson(JsonUtils.parseObject("{}"));
        assertNotNull(empty);
        assertFalse(empty.enabled());
        assertEquals(GoalAutoState.DEFAULT_INTERVAL_MS, empty.intervalMs());
        assertEquals(GoalAutoState.DEFAULT_MAX_ROUNDS, empty.maxRounds());
        assertEquals(GoalAutoState.DEFAULT_MAX_DURATION_MS, empty.maxDurationMs());
        assertEquals(GoalAutoState.STATUS_NEVER, empty.lastStatus());

        var onlyEnabled = GoalAutoState.fromJson(JsonUtils.parseObject("{\"enabled\":true}"));
        assertNotNull(onlyEnabled);
        assertTrue(onlyEnabled.enabled());
        assertEquals(GoalAutoState.DEFAULT_MAX_CONSECUTIVE_ERRORS,
            onlyEnabled.maxConsecutiveErrors());
        assertEquals(GoalAutoState.DEFAULT_MAX_STAGNANT_ROUNDS, onlyEnabled.maxStagnantRounds());

        assertNull(GoalAutoState.fromJson(JsonUtils.parseObject("{\"maxRounds\":101}")),
            "越界字段整体拒绝，调用方回落 disabled");
        assertNull(GoalAutoState.fromJson(JsonUtils.parseObject("{\"maxDurationMs\":-1}")));
    }

    // ── GoalStore auto ─────────────────────────────────────────────

    @Test
    void autoAndGoalLiveInSameFileAndReload(@TempDir Path dir) throws Exception {
        var store = new GoalStore(dir);
        assertTrue(store.create("s1", "同文件目标", "验收").ok());
        var enabled = state(true, 60_000, 5, 2, 0, NOW, 0, NOW + 60_000, 1);
        assertTrue(store.setAuto("s1", enabled).ok());

        var root = JsonUtils.parseObject(Files.readString(dir.resolve("s1.json")));
        assertEquals("同文件目标", root.getString("objective"), "goal 与 auto 同一 JSON");
        var auto = root.getObject("auto");
        assertNotNull(auto, "auto 必须与目标写在同一文件");
        assertEquals(2, auto.getInt("roundsUsed"));

        var reloaded = new GoalStore(dir);
        assertEquals("同文件目标", reloaded.get("s1").objective());
        assertEquals(2, reloaded.getAuto("s1").roundsUsed());
    }

    @Test
    void autoWritesDoNotBumpGoalVersion(@TempDir Path dir) {
        var store = new GoalStore(dir);
        assertTrue(store.create("s1", "目标", "").ok());
        long version = store.get("s1").version();

        assertTrue(store.setAuto("s1", state(true, 60_000, 5, 0, 0, NOW, 0, NOW, version)).ok());
        assertEquals(version, store.get("s1").version(), "setAuto 不得推进 goal.version");
        assertTrue(store.updateAuto("s1", cur -> state(true, cur.intervalMs(), cur.maxRounds(),
            cur.roundsUsed() + 1, cur.maxDurationMs(), cur.startedAt(), cur.deadlineAt(),
            cur.nextRunAt(), cur.lastGoalVersion())).ok());
        assertEquals(version, store.get("s1").version(), "updateAuto 不得推进 goal.version");

        assertTrue(store.update("s1", new GoalStore.Patch(null, "进度", null, null, null)).ok());
        assertEquals(version + 1, store.get("s1").version(), "goal update 才推进 version");
        assertTrue(store.getAuto("s1").enabled(), "goal update 保留 auto");
    }

    @Test
    void autoWriteFailureRollsBackDeterministically(@TempDir Path dir) throws Exception {
        var store = new GoalStore(dir);
        assertTrue(store.create("s1", "目标", "").ok());
        assertTrue(store.setAuto("s1", state(false, 60_000, 5, 0, 0, 0, 0, 0, 1)).ok());

        // 用同名目录让原子写在 move 阶段确定性失败，不依赖 POSIX 权限/root。
        Files.delete(dir.resolve("s1.json"));
        Files.createDirectory(dir.resolve("s1.json"));
        try {
            var failed = store.setAuto("s1",
                state(true, 60_000, 5, 0, 0, NOW, 0, NOW, 1));
            assertFalse(failed.ok(), "落盘失败必须返回错误");
            assertTrue(failed.error().contains("落盘失败"), failed.error());
            assertFalse(store.getAuto("s1").enabled(), "写失败必须回滚缓存");

            var failedUpdate = store.updateAuto("s1", cur -> state(true,
                cur.intervalMs(), cur.maxRounds(), cur.roundsUsed() + 9, cur.maxDurationMs(),
                cur.startedAt(), cur.deadlineAt(), cur.nextRunAt(), cur.lastGoalVersion()));
            assertFalse(failedUpdate.ok());
            assertEquals(0, store.getAuto("s1").roundsUsed(), "失败不得改缓存计数");
            assertTrue(Files.isDirectory(dir.resolve("s1.json")), "不得覆盖同名目录");
        } finally {
            Files.deleteIfExists(dir.resolve("s1.json"));
        }
    }

    // ── GoalAutoService ────────────────────────────────────────────

    private final AtomicLong clock = new AtomicLong(NOW);
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final AtomicInteger executions = new AtomicInteger();
    private GoalStore store;

    private GoalAutoService service(ProgramExecutor executor, ExecutorService dispatch) {
        store = new GoalStore();
        assertTrue(store.create("s1", "把研究做完", "给出结论").ok());
        return new GoalAutoService(store, task -> {
            executions.incrementAndGet();
            return executor.execute(task);
        }, sid -> alive.get(), true, clock::get, dispatch);
    }

    private GoalAutoService directService(ProgramResult result) {
        return service(task -> result, direct());
    }

    private void enable(GoalAutoService service, int maxRounds, long intervalMs,
                        long maxDurationMs, int maxErrors, int maxStagnant) {
        var goal = store.get("s1");
        var base = new GoalAutoState(false, intervalMs, maxRounds, 0, maxDurationMs, 0, 0, 0,
            0, 0, maxErrors, 0, maxStagnant, 0, GoalAutoState.STATUS_NEVER, "");
        assertTrue(store.setAuto("s1", base.enabledNow(clock.get(), goal.version())).ok());
    }

    @Test
    void roundBudgetAlreadyExhaustedDoesNotRunExtraRound() {
        var service = directService(ProgramResult.success("ok"));
        var goal = store.get("s1");
        // 持久化状态：预算已耗尽但仍 enabled/到期（防御性场景，如崩溃恢复后的不一致状态）。
        assertTrue(store.setAuto("s1", new GoalAutoState(true, 300_000, 1, 1, 0,
            clock.get(), 0, clock.get(), 0, 0, 3, 0, 3, goal.version(),
            GoalAutoState.STATUS_NEVER, "")).ok());

        service.start();
        service.tick(clock.get());

        assertEquals(0, executions.get(), "轮次预算已耗尽时不得再跑一轮（执行前必须检查）");
        assertFalse(store.getAuto("s1").enabled());
        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
    }

    @Test
    void durationBudgetAlreadyExhaustedDoesNotRunExtraRound() {
        var service = directService(ProgramResult.success("ok"));
        var goal = store.get("s1");
        assertTrue(store.setAuto("s1", new GoalAutoState(true, 300_000, 10, 0, 60_000,
            clock.get() - 120_000, clock.get() - 60_000, clock.get(), 0, 0, 3, 0, 3,
            goal.version(), GoalAutoState.STATUS_NEVER, "")).ok());

        service.start();
        service.tick(clock.get());

        assertEquals(0, executions.get(), "时长预算已耗尽时不得再跑一轮（执行前必须检查）");
        assertFalse(store.getAuto("s1").enabled());
        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
    }

    @Test
    void stagnationBlocksAtThresholdAcrossTicks() {
        var service = directService(ProgramResult.success("ok"));
        enable(service, 10, 300_000, 0, 10, 2);
        service.start();

        service.tick(clock.get());
        assertEquals(1, store.getAuto("s1").stagnantRounds());
        assertTrue(store.getAuto("s1").enabled());

        clock.set(store.getAuto("s1").nextRunAt());
        service.tick(clock.get());

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(2, auto.stagnantRounds());
        assertEquals(0, auto.nextRunAt());
        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
    }

    @Test
    void progressResetsStagnationAndTracksLatestVersion() {
        var service = service(task -> {
            var goal = store.get("s1");
            store.update("s1", new GoalStore.Patch(null, "推进 " + goal.version(),
                null, null, null));
            return ProgramResult.success("ok");
        }, direct());
        enable(service, 10, 300_000, 0, 10, 2);
        service.start();

        for (int i = 0; i < 3; i++) {
            service.tick(clock.get());
            clock.set(store.getAuto("s1").nextRunAt());
        }

        var auto = store.getAuto("s1");
        assertTrue(auto.enabled(), "每轮 version 前进不得触发停滞");
        assertEquals(0, auto.stagnantRounds());
        assertEquals(3, auto.roundsUsed());
        assertEquals(store.get("s1").version(), auto.lastGoalVersion(),
            "lastGoalVersion 必须跟上最新 goal.version");
    }

    @Test
    void skippedRetriesExactlyOnceWithoutResidual() {
        var service = directService(ProgramResult.skipped("会话忙"));
        enable(service, 10, 300_000, 0, 10, 10);
        service.start();

        service.tick(clock.get());
        assertEquals(1, executions.get());
        var auto = store.getAuto("s1");
        assertEquals(0, auto.roundsUsed(), "SKIPPED 不消耗轮次");
        assertEquals(clock.get() + GoalAutoService.SKIPPED_RETRY_MS, auto.nextRunAt());

        service.tick(clock.get());
        assertEquals(1, executions.get(), "未到 60s 不得重复执行");

        clock.set(auto.nextRunAt());
        service.tick(clock.get());
        assertEquals(2, executions.get(), "60s 后只重试一次");

        service.tick(clock.get());
        assertEquals(2, executions.get(), "重试后不得残留第二条排期");
        assertEquals(0, store.getAuto("s1").roundsUsed());
    }

    @Test
    void waitingLeavesNoSchedulerResidual() {
        var service = directService(ProgramResult.waiting("等待工具审批"));
        enable(service, 10, 300_000, 0, 10, 10);
        service.start();

        service.tick(clock.get());
        assertEquals(1, executions.get());
        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(0, auto.nextRunAt());

        clock.set(clock.get() + 24 * 60 * 60_000L);
        service.tick(clock.get());
        assertEquals(1, executions.get(), "WAITING 后不得残留重试");
        assertEquals(GoalStatus.PURSUING, store.get("s1").status());
    }

    @Test
    void deletedOrPausedGoalDoesNotResurrect() {
        var deleted = service(task -> {
            store.clear("s1");
            return ProgramResult.success("ok");
        }, direct());
        enable(deleted, 10, 300_000, 0, 10, 10);
        deleted.start();
        deleted.tick(clock.get());
        assertNull(store.get("s1"));
        assertFalse(store.getAuto("s1").enabled(), "删除后 auto 不得复活");
        deleted.tick(clock.get() + 3_600_000);
        assertEquals(1, executions.get());

        // 执行中被暂停：停止自动、不重排。
        reset();
        var paused = service(task -> {
            store.update("s1", new GoalStore.Patch(GoalStatus.PAUSED, null, null, null, null));
            return ProgramResult.success("ok");
        }, direct());
        enable(paused, 10, 300_000, 0, 10, 10);
        paused.start();
        paused.tick(clock.get());
        assertFalse(store.getAuto("s1").enabled());
        assertEquals(GoalStatus.PAUSED, store.get("s1").status());
        paused.tick(clock.get() + 3_600_000);
        assertEquals(1, executions.get());
    }

    @Test
    void stopDuringInflightFinishDoesNotExecuteAfterwards() {
        var queued = new QueuedExecutor();
        var service = service(task -> ProgramResult.success("ok"), queued);
        enable(service, 10, 300_000, 0, 10, 10);
        service.start();

        service.tick(clock.get());
        assertEquals(1, queued.queued.size());
        var inflight = queued.queued.get(0);
        service.stop();
        inflight.run();   // 在途轮次收尾仍会写结果/重排状态

        // 观察：stop 后 finish 仍把 auto 写成 enabled + nextRunAt（与 LoopService 的 stopped 短路不同），
        // 但 tick 已停，后续不会执行。已作为观察上报，见测试报告。
        var auto = store.getAuto("s1");
        assertTrue(auto.enabled(), "finish 未短路 stopped：状态仍为 enabled");
        assertTrue(auto.nextRunAt() > 0);

        service.tick(auto.nextRunAt());
        assertEquals(1, executions.get(), "stop 后 tick 不得再执行");
        service.stop();   // 幂等
    }

    @Test
    void disabledServiceDoesNothing() {
        store = new GoalStore();
        assertTrue(store.create("s1", "目标", "").ok());
        var service = new GoalAutoService(store, task -> {
            executions.incrementAndGet();
            return ProgramResult.success("ok");
        }, sid -> true, false, clock::get, direct());
        var goal = store.get("s1");
        assertTrue(store.setAuto("s1", new GoalAutoState(false, 300_000, 10, 0, 0, 0, 0, 0,
            0, 0, 3, 0, 3, goal.version(), GoalAutoState.STATUS_NEVER, "")
            .enabledNow(clock.get(), goal.version())).ok());

        service.start();
        service.schedule("s1");
        service.tick(clock.get());
        service.runClaimed(new com.jujin.harness.app.chat.program.ProgramTask(
            "goal-auto", "s1", com.jujin.harness.app.chat.program.ProgramSource.GOAL,
            "推进", clock.get(), Map.of()));
        service.tick(clock.get());

        assertEquals(0, executions.get(),
            "服务级 enabled=false：start/schedule/tick/runClaimed 都不得执行");
        assertTrue(store.getAuto("s1").enabled(),
            "服务停用不应改动目标自己的 auto 策略");
    }

    // ── 独立 scheduler（不被 LoopService 抢）────────────────────────

    @Test
    void goalSchedulerIsIndependentFromLoopScheduler() throws Exception {
        AtomicInteger loopExecutions = new AtomicInteger();
        ProgramExecutor loopRunner = task -> {
            loopExecutions.incrementAndGet();
            return ProgramResult.success("ok");
        };
        var loopScheduler = new SessionProgramScheduler(loopRunner);
        var loopStore = new LoopTaskStore();
        var loopService = new LoopService(loopStore, loopScheduler, loopRunner,
            stubSessionRepository("u1"), true);
        assertTrue(loopService.create(new LoopTask("loop-1", "s1", "提示", 60_000,
            clock.get(), true, clock.get(), clock.get(), 0, LoopTask.NEVER, "")).ok());
        assertEquals(1, loopScheduler.pending("s1").size());

        var goalService = service(task -> ProgramResult.success("ok"), direct());
        enable(goalService, 10, 300_000, 0, 10, 10);
        goalService.start();

        goalService.tick(clock.get());
        assertEquals(1, executions.get(), "goal tick 只跑目标任务");
        assertEquals(0, loopExecutions.get(), "goal tick 不得执行 loop 任务");
        assertEquals(1, loopScheduler.pending("s1").size(), "loop 任务仍留在自己的 scheduler");

        // LoopService 的生产构造函数用虚拟线程派发：用有界等待观察其执行，避免立即断言造成假红。
        loopService.tick(clock.get());
        assertTrue(awaitAtLeast(loopExecutions, 1, 5_000),
            "Loop 异步派发应在限时内执行一次");
        assertEquals(1, loopExecutions.get(), "Loop 只执行自己的任务一次");
        assertEquals(1, executions.get(), "Loop 执行不得触发 Goal 再跑一轮");
    }

    private void reset() {
        clock.set(NOW);
        alive.set(true);
        executions.set(0);
    }

    // ── GoalAbility / 工具面 ───────────────────────────────────────

    @Test
    void goalAutoAcceptsBoundaryValuesAndGoalGetExposesAuto() throws Exception {
        var store = new GoalStore();
        store.create("s1", "边界目标", "");
        var ability = new GoalAbility(store);
        var tools = ability.tools(Ability.Bindings.of("sessionId", "s1"));
        var auto = tool(tools, "goal_auto");

        assertTrue(auto.alwaysAsk());
        var enabled = auto.execute(JsonUtils.parseObject(
            "{\"enabled\":true,\"interval_minutes\":1,\"max_rounds\":1,"
                + "\"max_duration_minutes\":0}"));
        assertTrue(enabled.contains("已开启"), enabled);
        assertEquals(60_000, store.getAuto("s1").intervalMs());
        assertEquals(1, store.getAuto("s1").maxRounds());
        assertEquals(0, store.getAuto("s1").maxDurationMs(), "0 = 不限");
        assertEquals(0, store.getAuto("s1").deadlineAt());

        var listed = tool(tools, "goal_get").execute(JsonUtils.parseObject("{}"));
        var body = JsonUtils.parseObject(listed);
        assertNotNull(body.getObject("auto"), "goal_get 必须带 auto");
        assertEquals(1, body.getObject("auto").getInt("intervalMs") / 60_000);
    }

    @Test
    void chatFaceHas77ToolsAndGoalAuto(@TempDir Path dir) throws Exception {
        List<String> managed = List.of("harness.data.dir", "harness.app.dir", "freeway.db.url",
            "freeway.db.username", "freeway.db.password",
            "freeway.data.warmup.skip", "freeway.data.catchup.skip",
            "freeway.scheduler.daily.skip");
        Map<String, String> previous = new LinkedHashMap<>();
        for (String key : managed) previous.put(key, System.getProperty(key));
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.scheduler.daily.skip", "true");

        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try (var c = Freeway.create(
                new com.jujin.harness.app.AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(),
                new com.jujin.harness.app.ops.OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())) {
            appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = c.get(com.jujin.harness.market.store.AccountStore.class);
            var face = c.get(AbilityRegistry.class).resolve(ChatAgent.SPEC,
                Ability.Bindings.of(Map.of("market",
                    com.jujin.harness.market.Market.CN, "account", "default",
                    "userId", "face-test")));
            var names = face.tools().stream().map(t -> t.name()).toList();
            assertEquals(81, names.size(), "chat 核心工具面应为 81: " + names);
            assertTrue(names.contains("goal_auto"));
            assertTrue(names.contains("task"), "只读子代理 task 必须与普通工具并存");
        } finally {
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            for (var entry : previous.entrySet()) {
                if (entry.getValue() == null) System.clearProperty(entry.getKey());
                else System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }

    private static com.jujin.harness.agent.tool.ToolDef tool(
        List<com.jujin.harness.agent.tool.ToolDef> tools, String name) {
        return tools.stream().filter(t -> t.name().equals(name)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + name));
    }

    // ── helpers ─────────────────────────────────────────────────────

    /** 有界轮询：等待异步计数达到目标；只在超时后失败，不靠固定 sleep。 */
    private static boolean awaitAtLeast(AtomicInteger counter, int target, long timeoutMs)
        throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (counter.get() >= target) return true;
            Thread.sleep(10);
        }
        return counter.get() >= target;
    }

    private static ExecutorService direct() {
        return new AbstractExecutorService() {
            @Override public void execute(Runnable command) { command.run(); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }
        };
    }

    private static ChatSessionRepository stubSessionRepository(String userId) {
        return (ChatSessionRepository) Proxy.newProxyInstance(
            ChatSessionRepository.class.getClassLoader(),
            new Class<?>[]{ChatSessionRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "userIdOf" -> userId;
                case "sessionAccount" -> "default";
                case "toString" -> "stub-repo";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return 0;
    }

    /** 只入队、不执行的 ExecutorService：用于 stop 与在途 finish 交错。 */
    private static final class QueuedExecutor extends AbstractExecutorService {
        final List<Runnable> queued = new ArrayList<>();
        private volatile boolean shutdown;

        @Override public void execute(Runnable command) {
            if (shutdown) throw new java.util.concurrent.RejectedExecutionException("stopped");
            queued.add(command);
        }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() {
            shutdown = true;
            var copy = new ArrayList<>(queued);
            queued.clear();
            return copy;
        }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }
}
