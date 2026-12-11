package com.jujin.harness.app.chat.loop;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramTask;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Loop Phase 3 契约补充测试（开发者测试之外的边界）：
 * store 坏数据/非法 session/纯内存/读失败/并发 apply；claimDue 语义与并发；
 * LoopService 只 claim 派发、一次性 SKIPPED 重试、finish 与 interval/disable 交错；
 * LoopAbility run_at+interval/跨会话隔离/alwaysAsk；RuntimeHook stop 后 tick 线程退出。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class LoopPhase3ContractTest {

    // ── LoopTaskStore ────────────────────────────────────────────────

    private static LoopTask task(String sessionId, String id, long createdAt) {
        return new LoopTask(id, sessionId, "提示-" + id, 60_000, createdAt + 60_000,
            true, createdAt, createdAt, 0, LoopTask.NEVER, "");
    }

    private static List<String> ids(List<LoopTask> tasks) {
        return tasks.stream().map(LoopTask::id).toList();
    }

    @Test
    void corruptFileAndUnknownStatusAreSkipped(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("s1.json"), """
            {"version":1,"tasks":[
              {"id":"good","sessionId":"s1","prompt":"ok","intervalMs":60000,
               "nextRunAt":1,"enabled":true,"createdAt":1,"updatedAt":1,
               "lastRunAt":0,"lastStatus":"never","lastError":""},
              {"id":"weird","sessionId":"s1","prompt":"bad","intervalMs":60000,
               "nextRunAt":1,"enabled":true,"createdAt":2,"updatedAt":2,
               "lastRunAt":0,"lastStatus":"paused","lastError":""},
              {"sessionId":"s1","prompt":"no-id","intervalMs":60000,"nextRunAt":1,"enabled":true}
            ]}
            """);
        Files.writeString(dir.resolve("s2.json"), "{not-json");

        var store = new LoopTaskStore(dir);

        assertEquals(List.of("good"), ids(store.list("s1")),
            "未知 lastStatus / 缺字段的条目必须跳过，其余照常加载");
        assertTrue(store.list("s2").isEmpty(), "坏文件必须被忽略而不是让启动失败");
        assertEquals(List.of("good"), ids(store.all()));
    }

    @Test
    void invalidSessionIdIsNeverPersisted(@TempDir Path dir) throws Exception {
        var store = new LoopTaskStore(dir);
        // 非法会话只驻内存（与 chat.session.persist=false 同语义），绝不写盘/越出目录。
        assertTrue(store.create(task("../evil", "x", 1)).ok());
        assertTrue(store.create(task("a/b", "y", 2)).ok());
        assertTrue(store.create(task("s1", "ok", 3)).ok());

        try (var files = Files.list(dir)) {
            assertEquals(List.of("s1.json"), files.map(p -> p.getFileName().toString()).sorted().toList(),
                "非法 sessionId 不得落盘（也不能越出 loops 目录）");
        }
        assertNull(new LoopTaskStore(dir).get("../evil", "x"));
        assertNull(new LoopTaskStore(dir).get("a/b", "y"));
        assertEquals(List.of("x"), ids(store.list("../evil")), "同实例内仍可见（纯内存语义）");
    }

    @Test
    void persistFalseWritesNothing(@TempDir Path dir) {
        String previous = System.getProperty("harness.data.dir");
        System.setProperty("harness.data.dir", dir.toString());
        try {
            var memory = new LoopTaskStore(false);
            assertTrue(memory.create(task("s1", "a", 1)).ok());
            assertEquals(List.of("a"), ids(memory.list("s1")));
            assertFalse(Files.exists(dir.resolve("sessions").resolve("loops")),
                "chat.session.persist=false 不得写 loops 目录");
            assertNull(new LoopTaskStore(false).get("s1", "a"), "纯内存不跨实例");

            var persisted = new LoopTaskStore(true);
            assertTrue(persisted.create(task("s2", "b", 1)).ok());
            assertTrue(Files.exists(dir.resolve("sessions").resolve("loops").resolve("s2.json")),
                "persist=true 应落到 <data>/sessions/loops");
        } finally {
            if (previous == null) System.clearProperty("harness.data.dir");
            else System.setProperty("harness.data.dir", previous);
        }
    }

    @Test
    void readFailureLocksSessionAndNeverOverwrites(@TempDir Path dir) throws Exception {
        // loops/s1.json 是目录：读取失败 → 闭锁该会话，写操作拒绝且不得覆盖。
        Files.createDirectories(dir.resolve("s1.json"));
        var store = new LoopTaskStore(dir);

        assertTrue(store.list("s1").isEmpty(), "读失败不得抛异常");
        var created = store.create(task("s1", "a", 1));
        assertFalse(created.ok(), "读失败会话必须拒绝写入而不是假成功");
        assertTrue(created.error().contains("拒绝写入"), created.error());
        assertTrue(Files.isDirectory(dir.resolve("s1.json")), "不得覆盖同名目录");
        assertEquals(0, store.cachedCount(), "读失败不得留下半份内存数据");

        // 闭锁是进程内语义：同实例修复文件后仍拒绝（必须重启/new shell 新实例）。
        Files.delete(dir.resolve("s1.json"));
        assertFalse(store.create(task("s1", "a", 1)).ok(), "同实例仍处于读失败闭锁");

        // 新实例（等价重启）看到的是“无文件”，可正常创建并落盘。
        var restarted = new LoopTaskStore(dir);
        assertTrue(restarted.create(task("s1", "a", 1)).ok());
        assertTrue(Files.isRegularFile(dir.resolve("s1.json")));
    }

    @Test
    void applySerializesConcurrentReadModifyWrite(@TempDir Path dir) throws Exception {
        var store = new LoopTaskStore(dir);
        assertTrue(store.create(task("s1", "a", 1)).ok());
        int rounds = 40;
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread intervalWriter = Thread.ofVirtual().start(() -> {
            try {
                start.await();
                for (int i = 0; i < rounds; i++) {
                    assertTrue(store.apply("s1", "a", cur -> cur.withSchedule(
                        cur.intervalMs() + 60_000, cur.nextRunAt(), cur.enabled(), 2)).ok());
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        Thread finisher = Thread.ofVirtual().start(() -> {
            try {
                start.await();
                for (int i = 0; i < rounds; i++) {
                    assertTrue(store.apply("s1", "a", cur -> cur.withRun(
                        3, LoopTask.SUCCESS, "", cur.nextRunAt(), cur.enabled(), 3)).ok());
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        start.countDown();
        intervalWriter.join(10_000);
        finisher.join(10_000);

        assertNull(failure.get(), () -> "apply 线程异常: " + failure.get());
        var saved = store.get("s1", "a");
        assertEquals(60_000L + rounds * 60_000L, saved.intervalMs(),
            "并发 apply 必须基于最新任务做读改写，不得丢失 interval 累加");
    }

    @Test
    void updateCannotMoveAcrossSessionsOrTouchMissingTask(@TempDir Path dir) {
        var store = new LoopTaskStore(dir);
        assertTrue(store.create(task("s1", "a", 1)).ok());

        var foreign = new LoopTask("a", "s2", "跨会话改写", 60_000, 2, true, 2, 2,
            0, LoopTask.NEVER, "");
        var moved = store.update(foreign);
        assertFalse(moved.ok(), "不能用 s2 的任务对象改写 s1 的同名任务");
        assertTrue(moved.error().contains("不存在"), moved.error());
        assertEquals("提示-a", store.get("s1", "a").prompt(), "原任务不得被改动");
        assertNull(new LoopTaskStore(dir).get("s2", "a"), "不得凭空创建 s2 任务");

        var missing = store.update(new LoopTask("nope", "s1", "x", 0, 1, true, 1, 1,
            0, LoopTask.NEVER, ""));
        assertFalse(missing.ok());
        assertTrue(missing.error().contains("不存在"), missing.error());
    }

    @Test
    void allOrdersByCreatedAtAcrossSessions(@TempDir Path dir) {
        var store = new LoopTaskStore(dir);
        assertTrue(store.create(task("s1", "late", 300)).ok());
        assertTrue(store.create(task("s1", "early", 100)).ok());
        assertTrue(store.create(task("s2", "mid", 200)).ok());

        assertEquals(List.of("early", "mid", "late"), ids(store.all()),
            "all() 跨会话按 createdAt 升序");
    }

    // ── ProgramScheduler.claimDue ────────────────────────────────────

    private static ProgramTask programTask(String id, long runAt) {
        return new ProgramTask(id, "s1",
            com.jujin.harness.app.chat.program.ProgramSource.LOOP, "提示-" + id, runAt, Map.of());
    }

    private static List<String> taskIds(List<ProgramTask> tasks) {
        return tasks.stream().map(ProgramTask::taskId).toList();
    }

    @Test
    void claimDueTakesDueTasksInOrderWithoutCallingExecutor() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            return ProgramResult.success("unused");
        });
        scheduler.schedule(programTask("late", 300));
        scheduler.schedule(programTask("early", 100));
        scheduler.schedule(programTask("mid", 200));
        scheduler.schedule(programTask("future", 400));

        var claimed = scheduler.claimDue(200);

        assertEquals(List.of("early", "mid"), taskIds(claimed), "按 runAt 升序原子取出");
        assertEquals(0, executions.get(), "claimDue 不得调用 executor");
        assertTrue(scheduler.tick(200).isEmpty(), "已取出的任务不得再次到期");
        assertEquals(List.of("late", "future"),
            taskIds(scheduler.pending("s1")));
    }

    @Test
    void claimDueAndTickConcurrentlyNeverDuplicate() throws Exception {
        int taskCount = 6;
        for (int round = 0; round < 10; round++) {
            final int currentRound = round;
            List<String> executed = new CopyOnWriteArrayList<>();
            var scheduler = new SessionProgramScheduler(task -> {
                executed.add(task.taskId());
                return ProgramResult.success("ok");
            });
            for (int i = 0; i < taskCount; i++) {
                scheduler.schedule(programTask("t" + i, 0));
            }

            CountDownLatch start = new CountDownLatch(1);
            List<String> claimed = new CopyOnWriteArrayList<>();
            Throwable[] failure = new Throwable[1];
            Thread claimer = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    scheduler.claimDue(0).forEach(t -> claimed.add(t.taskId()));
                } catch (Throwable t) {
                    failure[0] = t;
                }
            });
            Thread ticker = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    scheduler.tick(0);
                } catch (Throwable t) {
                    failure[0] = t;
                }
            });
            start.countDown();
            claimer.join(10_000);
            ticker.join(10_000);

            assertNull(failure[0], () -> "round " + currentRound + " 线程异常: " + failure[0]);
            if (failure[0] != null) return;
            assertEquals(taskCount, claimed.size() + executed.size(),
                () -> "round " + currentRound + " 每个任务必须恰好被 claim 或 tick 取走一次");
            Set<String> union = new HashSet<>(claimed);
            union.addAll(executed);
            assertEquals(taskCount, union.size(), () -> "round " + currentRound + " 不得重复领取");
            assertTrue(claimed.stream().noneMatch(executed::contains),
                () -> "round " + currentRound + " 同一任务不得既 claim 又执行");
            assertTrue(scheduler.pending("s1").isEmpty());
        }
    }

    // ── LoopService ─────────────────────────────────────────────────

    private final AtomicLong clock = new AtomicLong(1_000_000L);

    private static LoopTask loopTask(String id, long intervalMs, long nextRunAt) {
        return new LoopTask(id, "s1", "提示-" + id, intervalMs, nextRunAt, true,
            1_000L, 1_000L, 0L, LoopTask.NEVER, "");
    }

    @Test
    void tickOnlyClaimsAndDispatchesToExecutor() {
        var queued = new QueuedExecutor();
        AtomicInteger executed = new AtomicInteger();
        var store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(store, scheduler,
            task -> {
                executed.incrementAndGet();
                return ProgramResult.success("ok");
            },
            sid -> true, true, clock::get, queued);

        service.create(loopTask("a", 60_000, clock.get()));
        service.tick(clock.get());

        assertEquals(0, executed.get(), "tick 不得在调用线程同步执行任务");
        assertEquals(1, queued.queued.size(), "tick 只负责派发");
        assertTrue(scheduler.pending("s1").isEmpty(), "任务已被 claim 出队");
        assertEquals(LoopTask.NEVER, store.get("s1", "a").lastStatus(),
            "异步执行开始前不得写 running");

        queued.queued.get(0).run();

        assertEquals(1, executed.get());
        var saved = store.get("s1", "a");
        assertEquals(LoopTask.SUCCESS, saved.lastStatus());
        assertEquals(clock.get() + 60_000, saved.nextRunAt());
        assertEquals(1, scheduler.pending("s1").size(), "完成后重排下一次");
    }

    @Test
    void oneShotSkippedRetriesAfter60sThenEndsOnSuccess() {
        AtomicInteger calls = new AtomicInteger();
        var store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(store, scheduler,
            task -> calls.getAndIncrement() == 0
                ? ProgramResult.skipped("会话忙")
                : ProgramResult.success("ok"),
            sid -> true, true, clock::get, TestExecutors.direct());

        service.create(loopTask("once", 0, clock.get()));
        long start = clock.get();

        service.tick(start);

        var skipped = store.get("s1", "once");
        assertEquals(LoopTask.SKIPPED, skipped.lastStatus());
        assertTrue(skipped.enabled(), "一次性任务 SKIPPED 后仍需重试");
        assertEquals(start + LoopService.SKIPPED_RETRY_MS, skipped.nextRunAt(),
            "一次性任务 SKIPPED 固定 60s 后重试");
        assertEquals(List.of("once"), taskIds(scheduler.pending("s1")));

        clock.set(start + LoopService.SKIPPED_RETRY_MS);
        service.tick(clock.get());

        var done = store.get("s1", "once");
        assertEquals(LoopTask.SUCCESS, done.lastStatus());
        assertFalse(done.enabled(), "重试成功后一次性任务结束");
        assertEquals(0, done.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty());
        assertEquals(2, calls.get());
    }

    @Test
    void updateDuringRunKeepsNewInterval() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(store, scheduler,
            task -> {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release 等待超时");
                }
                return ProgramResult.success("ok");
            },
            sid -> true, true, clock::get, TestExecutors.direct());

        service.create(loopTask("a", 60_000, clock.get()));

        Throwable[] failure = new Throwable[1];
        Thread tickThread = Thread.ofVirtual().start(() -> {
            try {
                service.tick(clock.get());
            } catch (Throwable t) {
                failure[0] = t;
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS), "执行器应已开始执行");

        // 执行中改 interval：新值必须保留到 finish 的重排里，不能被旧值覆盖。
        var updated = service.update("s1", "a",
            new LoopService.Patch(null, 120_000L, null, false));
        assertTrue(updated.ok(), updated.error());
        release.countDown();
        tickThread.join(5_000);

        assertFalse(tickThread.isAlive());
        assertNull(failure[0], () -> "tick 线程异常: " + failure[0]);
        if (failure[0] != null) return;

        var saved = store.get("s1", "a");
        assertEquals(120_000, saved.intervalMs());
        assertEquals(clock.get() + 120_000, saved.nextRunAt(),
            "运行中更新的新 interval 不得被 finish 覆盖回旧值");
        var pending = scheduler.pending("s1");
        assertEquals(1, pending.size());
        assertEquals(clock.get() + 120_000, pending.get(0).runAt());
    }

    @Test
    void disableWithIntervalChangeDuringRunLeavesNoSchedule() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(store, scheduler,
            task -> {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release 等待超时");
                }
                return ProgramResult.success("ok");
            },
            sid -> true, true, clock::get, TestExecutors.direct());

        service.create(loopTask("a", 60_000, clock.get()));

        Throwable[] failure = new Throwable[1];
        Thread tickThread = Thread.ofVirtual().start(() -> {
            try {
                service.tick(clock.get());
            } catch (Throwable t) {
                failure[0] = t;
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        // 执行中同时停用并改 interval：finish 必须以最新状态为准，且撤销调度。
        var updated = service.update("s1", "a",
            new LoopService.Patch(null, 120_000L, false, false));
        assertTrue(updated.ok(), updated.error());
        release.countDown();
        tickThread.join(5_000);

        assertNull(failure[0]);
        var saved = store.get("s1", "a");
        assertEquals(120_000, saved.intervalMs(), "interval 变更保留");
        assertFalse(saved.enabled(), "执行中停用后保持停用");
        assertEquals(0, saved.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty(), "停用后不得残留调度");
    }

    @Test
    void waitingDuringRunAfterIntervalChangeLeavesNoSchedule() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(store, scheduler,
            task -> {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release 等待超时");
                }
                return ProgramResult.waiting("等待工具审批");
            },
            sid -> true, true, clock::get, TestExecutors.direct());

        service.create(loopTask("a", 60_000, clock.get()));

        Throwable[] failure = new Throwable[1];
        Thread tickThread = Thread.ofVirtual().start(() -> {
            try {
                service.tick(clock.get());
            } catch (Throwable t) {
                failure[0] = t;
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        // 执行中改 interval 会重新排期；WAITING 必须停用任务并撤销该排期。
        var updated = service.update("s1", "a",
            new LoopService.Patch(null, 120_000L, null, false));
        assertTrue(updated.ok(), updated.error());
        release.countDown();
        tickThread.join(5_000);

        assertNull(failure[0]);
        var saved = store.get("s1", "a");
        assertEquals(LoopTask.WAITING, saved.lastStatus());
        assertEquals("等待工具审批", saved.lastError());
        assertFalse(saved.enabled(), "WAITING 后不自动重试");
        assertEquals(0, saved.nextRunAt());
        assertEquals(120_000, saved.intervalMs(), "interval 变更本身保留");
        assertTrue(scheduler.pending("s1").isEmpty(),
            "WAITING 后不得残留运行中 update 排下的重试: " + taskIds(scheduler.pending("s1")));
    }

    // ── LoopAbility ─────────────────────────────────────────────────

    private static final long ABILITY_NOW = 1_794_000_000_000L;
    private static final DateTimeFormatter CN_FORMAT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private LoopTaskStore abilityStore;
    private SessionProgramScheduler abilityScheduler;
    private LoopAbility ability;

    private void setUpAbility() {
        abilityStore = new LoopTaskStore();
        abilityScheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        var service = new LoopService(abilityStore, abilityScheduler,
            task -> ProgramResult.success("ok"), sid -> true, true,
            () -> ABILITY_NOW, TestExecutors.direct());
        ability = new LoopAbility(service);
    }

    private String call(String tool, String sessionId, String json) throws Exception {
        ToolDef def = ability.tools(Ability.Bindings.of("sessionId", sessionId)).stream()
            .filter(t -> t.name().equals(tool))
            .findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具: " + tool));
        return def.execute(JsonUtils.parseObject(json));
    }

    private static long expectedEpoch(String cn) {
        return LocalDateTime.parse(cn, CN_FORMAT)
            .atZone(TimeUtils.CN_ZONE).toInstant().toEpochMilli();
    }

    @Test
    void runAtWithIntervalStartsAtRunAtInCnZone() throws Exception {
        setUpAbility();
        String runAt = "2026-12-12 09:30";

        String out = call("loop_create", "s1",
            "{\"prompt\":\"开盘提醒\",\"interval_minutes\":30,\"run_at\":\"" + runAt + "\"}");
        JsonObject task = JsonUtils.parseObject(out).getObject("task");
        assertNotNull(task, out);

        var saved = abilityStore.get("s1", task.getString("id"));
        assertEquals(1_800_000, saved.intervalMs());
        assertFalse(saved.oneShot());
        assertEquals(expectedEpoch(runAt), saved.nextRunAt(),
            "interval + run_at：首次必须在 run_at（CN 时区）");

        var listed = JsonUtils.parseObject(call("loop_list", "s1", "{}"));
        var row = listed.getArray("tasks").getObject(0);
        assertEquals(runAt, row.getString("next_run"), "回显按 CN 格式");
        assertEquals(30, row.getInt("interval_minutes"));
        assertEquals(Boolean.FALSE, row.getBoolean("one_shot"));
    }

    @Test
    void crossSessionTaskIdCannotBeUpdatedOrDeleted() throws Exception {
        setUpAbility();
        String id = JsonUtils.parseObject(call("loop_create", "s2",
            "{\"prompt\":\"s2 的任务\",\"interval_minutes\":5}"))
            .getObject("task").getString("id");

        assertTrue(call("loop_update", "s1",
            "{\"task_id\":\"" + id + "\",\"prompt\":\"跨会话篡改\"}").contains("任务不存在"),
            "其它会话的 task_id 不得被 update");
        assertTrue(call("loop_delete", "s1",
            "{\"task_id\":\"" + id + "\"}").contains("任务不存在"),
            "其它会话的 task_id 不得被 delete");

        var untouched = abilityStore.get("s2", id);
        assertNotNull(untouched);
        assertEquals("s2 的任务", untouched.prompt());
        assertEquals(1, abilityScheduler.pending("s2").size(), "跨会话操作不得影响原调度");
    }

    @Test
    void writeToolsUseAlwaysAskHardGate() {
        setUpAbility();
        List<ToolDef> tools = ability.tools(Ability.Bindings.of("sessionId", "s1"));
        for (String name : List.of("loop_create", "loop_update", "loop_delete")) {
            ToolDef def = tools.stream().filter(t -> t.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("缺少工具: " + name));
            assertTrue(def.alwaysAsk(), name + " 必须走 alwaysAsk 硬闸（AUTO/记忆不可绕过）");
            assertFalse(def.readOnly(), name + " 不是只读工具");
            assertFalse(ability.autoAllow(name, false), name + " 默认审批，不自动放行");
        }
        ToolDef list = tools.stream().filter(t -> t.name().equals("loop_list")).findFirst()
            .orElseThrow();
        assertTrue(list.readOnly());
        assertFalse(list.alwaysAsk());
        assertTrue(ability.autoAllow("loop_list", true));
    }

    // ── RuntimeHook ─────────────────────────────────────────────────

    @Test
    void containerStopTerminatesLoopTickThread(@TempDir Path dir) throws Exception {
        List<String> managed = List.of(
            "harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir",
            "freeway.db.url", "freeway.db.username", "freeway.db.password",
            "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
            "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
            "freeway.scheduler.daily.skip", "LLM_API_KEY");
        Map<String, String> previous = new LinkedHashMap<>();
        for (String key : managed) previous.put(key, System.getProperty(key));

        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        System.setProperty("LLM_API_KEY", "sk-test");

        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        com.jujin.freeway.boot.AppRuntime app = null;
        Thread tickThread = null;
        try {
            // 预置股票索引缓存 → 启动读取缓存，不触网（与 AgentAppSmokeTest 同源）。
            Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            Files.writeString(cacheDir.resolve("stocks.jsonl"),
                "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");

            app = com.jujin.freeway.boot.FreewayApp.create(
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
                    new FlowModule(), new HttpModule())
                .config(com.jujin.harness.app.AppConfigLoader.load(
                    com.jujin.harness.app.AgentApp.class.getClassLoader()))
                .autoDiscovery(false)
                .start();

            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            tickThread = awaitThread("chat-loop-tick", 5_000);
            assertNotNull(tickThread, "Loop RuntimeHook 应启动 chat-loop-tick 线程");
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            for (var entry : previous.entrySet()) {
                if (entry.getValue() == null) System.clearProperty(entry.getKey());
                else System.setProperty(entry.getKey(), entry.getValue());
            }
        }

        if (tickThread != null) {
            tickThread.join(5_000);
            assertFalse(tickThread.isAlive(), "容器 stop 后 chat-loop-tick 必须退出");
        }
        // 在途任务 stop 语义（shutdownNow 中断执行器）未在此断言：难以稳定复现，
        // 不用偶发时序冒充覆盖；如需钉住应在 LoopService.stop 提供可等待的终止信号后补。
    }

    private static Thread awaitThread(String name, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            Thread found = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().equals(name))
                .findFirst().orElse(null);
            if (found != null) return found;
            Thread.sleep(10);
        }
        return null;
    }

    /** 只入队、不执行的 ExecutorService：证明 tick 只派发。 */
    private static final class QueuedExecutor extends AbstractExecutorService {
        final List<Runnable> queued = new ArrayList<>();
        private volatile boolean shutdown;

        @Override public void execute(Runnable command) {
            if (shutdown) throw new RejectedExecutionException("stopped");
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
