package com.jujin.harness.app.chat.subagent;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C5 补充契约（SubagentTaskManagerTest/SubagentAsyncAbilityTest 之外的边界）：
 * FIFO 排队与名额释放、排队中 wait、终态保留/清理、stop 竞态、跨会话隔离、
 * 工具 JSON/readOnly/超时、同步 task 与只读画像回归。
 */
class SubagentAsyncPhaseC5Test {

    private static final String SID = "s1";

    private static final class Blocking implements SubagentRunner {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();
        final List<String> prompts = java.util.Collections.synchronizedList(new ArrayList<>());
        final boolean ignoreInterrupt;

        Blocking() { this(false); }
        Blocking(boolean ignoreInterrupt) { this.ignoreInterrupt = ignoreInterrupt; }

        @Override public SubagentResult run(String prompt, String sessionId, String accountId) {
            started.incrementAndGet();
            prompts.add(prompt);
            if (ignoreInterrupt) {
                while (release.getCount() > 0) {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        // 故意忽略中断：验证 stop 先落终态后，迟到结果不得覆盖
                        Thread.interrupted();
                    }
                }
            } else {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
            return SubagentResult.success("done:" + prompt, 1, List.of("get_quote"));
        }
    }

    private static void await(BooleanSupplier cond, String what) {
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待被中断: " + what);
            }
        }
        fail("等待超时: " + what);
    }

    private static SubagentTaskManager.StartResult start(SubagentTaskManager m, String prompt, String sid) {
        return m.start(prompt, sid, "default");
    }

    /** 并发槽不保证按提交顺序：返回当前真正处于 queued 的任务 id。 */
    private static String awaitQueued(SubagentTaskManager m, String sid, String... ids) {
        final String[] found = new String[1];
        await(() -> {
            for (String id : ids) {
                if ("queued".equals(m.status(id, sid).status())) {
                    found[0] = id;
                    return true;
                }
            }
            return false;
        }, "出现排队任务");
        return found[0];
    }


    // ── 排队 / 名额 ─────────────────────────────────────────────

    @Test
    void queuedStopFreesSlotAndRunnerIsNeverInvoked() {
        var runner = new Blocking();
        var m = new SubagentTaskManager(runner);
        var a = start(m, "pa", SID);
        var b = start(m, "pb", SID);
        var c = start(m, "pc", SID);
        await(() -> runner.started.get() == 2, "两个执行中");
        String queuedId = awaitQueued(m, SID, a.taskId(), b.taskId(), c.taskId());
        String queuedPrompt = queuedId.equals(a.taskId()) ? "pa"
            : queuedId.equals(b.taskId()) ? "pb" : "pc";

        var stopped = m.stop(queuedId, SID);
        assertEquals("cancelled", stopped.status());
        assertEquals(2, m.activeCount(SID), "stop queued 必须释放总量名额");

        var d = start(m, "pd", SID);
        assertTrue(d.ok(), d.error());
        runner.release.countDown();

        assertTrue(m.wait(a.taskId(), SID, 5_000).terminal());
        assertTrue(m.wait(b.taskId(), SID, 5_000).terminal());
        assertTrue(m.wait(d.taskId(), SID, 5_000).terminal());
        assertFalse(runner.prompts.contains(queuedPrompt),
            "已取消的排队任务不得执行: " + runner.prompts);
        assertTrue(runner.prompts.contains("pd"), "释放的名额应让后续任务执行: " + runner.prompts);
        assertEquals("cancelled", m.wait(queuedId, SID, 100).status());
    }

    @Test
    void quotaCountsQueuedAndRejectsNinth() {
        var runner = new Blocking();
        var m = new SubagentTaskManager(runner);
        for (int i = 0; i < SubagentTaskManager.MAX_TASKS_PER_SESSION; i++) {
            assertTrue(start(m, "t" + i, SID).ok());
        }
        var over = start(m, "over", SID);
        assertFalse(over.ok());
        assertTrue(over.error().contains("上限 8"), over.error());
        assertEquals(8, m.activeCount(SID));
        runner.release.countDown();
    }

    @Test
    void waitOnQueuedReturnsQueuedThenSucceedsAfterSlotFrees() {
        var runner = new Blocking();
        var m = new SubagentTaskManager(runner);
        var a = start(m, "pa", SID);
        var b = start(m, "pb", SID);
        var c = start(m, "pc", SID);
        await(() -> runner.started.get() == 2, "两个执行中");
        String queuedId = awaitQueued(m, SID, a.taskId(), b.taskId(), c.taskId());
        String queuedPrompt = queuedId.equals(a.taskId()) ? "pa"
            : queuedId.equals(b.taskId()) ? "pb" : "pc";

        var queuedWait = m.wait(queuedId, SID, 150);
        assertEquals("queued", queuedWait.status());
        assertNull(queuedWait.error());
        assertNull(queuedWait.result(), "排队中的 wait 超时不返回结果");

        runner.release.countDown();
        var done = m.wait(queuedId, SID, 5_000);
        assertTrue(done.terminal());
        assertEquals("done:" + queuedPrompt, done.result().answer());
    }

    // ── wait / 中断 / stop 竞态 ─────────────────────────────────

    @Test
    void interruptedWaitDoesNotCancelTaskAndLaterWaitSucceeds() {
        var runner = new Blocking();
        var m = new SubagentTaskManager(runner);
        var a = start(m, "pa", SID);
        await(() -> runner.started.get() == 1, "开始执行");

        try {
            Thread.currentThread().interrupt();
            var waited = m.wait(a.taskId(), SID, 3_000);
            assertTrue(waited.error().contains("中断"), waited.error());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals("running", m.status(a.taskId(), SID).status(), "中断 wait 不得取消任务");

        runner.release.countDown();
        var later = m.wait(a.taskId(), SID, 5_000);
        assertTrue(later.terminal());
        assertEquals("done:pa", later.result().answer());
        assertEquals(1, runner.started.get());
    }

    @Test
    void lateRunnerResultCannotOverwriteCancelled() {
        var runner = new Blocking(true);
        var m = new SubagentTaskManager(runner);
        var a = start(m, "pa", SID);
        await(() -> runner.started.get() == 1, "开始执行");

        var stopped = m.stop(a.taskId(), SID);
        assertEquals("cancelled", stopped.status());
        runner.release.countDown();

        var waited = m.wait(a.taskId(), SID, 5_000);
        assertEquals("cancelled", waited.status(), "迟到结果不得覆盖 stop 终态");
        assertEquals(SubagentResult.Status.CANCELLED, waited.result().status());
        assertEquals("cancelled", m.stop(a.taskId(), SID).status(), "重复 stop 幂等");
    }

    @Test
    void crossSessionCannotStopOrReadAnotherSessionsTask() {
        var runner = new Blocking();
        var m = new SubagentTaskManager(runner);
        var a = start(m, "pa", SID);
        await(() -> runner.started.get() == 1, "开始执行");

        var crossStop = m.stop(a.taskId(), "s2");
        assertTrue(crossStop.error().contains("不属于当前会话"), crossStop.error());
        var crossStatus = m.status(a.taskId(), "s2");
        assertTrue(crossStatus.error().contains("不属于当前会话"), crossStatus.error());
        assertEquals("running", m.status(a.taskId(), SID).status(), "越权 stop 不得影响任务");

        runner.release.countDown();
        assertTrue(m.wait(a.taskId(), SID, 5_000).terminal());
    }

    @Test
    void cancelSessionOnlyAffectsThatSession() {
        var runner = new Blocking();
        var m = new SubagentTaskManager(runner);
        var a = start(m, "pa", SID);
        var b = start(m, "pb", SID);
        var other = start(m, "px", "s2");
        await(() -> runner.started.get() == 3, "三个会话任务都开始");

        m.cancelSession(SID);

        assertEquals("cancelled", m.status(a.taskId(), SID).status());
        assertEquals("cancelled", m.status(b.taskId(), SID).status());
        assertEquals("running", m.status(other.taskId(), "s2").status(), "不得误伤其它会话");
        runner.release.countDown();
        assertTrue(m.wait(other.taskId(), "s2", 5_000).terminal());
    }

    // ── 终态保留 / 清理 ─────────────────────────────────────────

    @Test
    void terminalResultIsRetainedThenPrunedWhileRunningIsKept() throws Exception {
        var quick = (SubagentRunner) (p, s, a) -> SubagentResult.success("ok", 1, List.of());
        var m = new SubagentTaskManager(quick);
        var done = start(m, "done", SID);
        assertTrue(m.wait(done.taskId(), SID, 5_000).terminal());
        assertEquals(SubagentTaskManager.RESULT_RETENTION_MS, 30 * 60_000L);

        // 未到期：仍可读
        assertEquals("success", m.status(done.taskId(), SID).status());

        // 把 finishedAt 拨回 31 分钟前，下一次 start 触发 prune
        age(m, done.taskId(), SubagentTaskManager.RESULT_RETENTION_MS + 60_000L);
        start(m, "trigger", "s2");
        assertTrue(m.status(done.taskId(), SID).error().contains("任务不存在"),
            "过期终态必须被清理");

        // running 不清理（finishedAt=0）
        var runner = new Blocking();
        var m2 = new SubagentTaskManager(runner);
        var running = m2.start("run", SID, "default");
        await(() -> runner.started.get() == 1, "开始执行");
        age(m2, running.taskId(), SubagentTaskManager.RESULT_RETENTION_MS + 60_000L);
        m2.start("trigger2", "s2", "default");
        assertEquals("running", m2.status(running.taskId(), SID).status(),
            "running 任务不参与 TTL 清理");
        runner.release.countDown();
    }

    @SuppressWarnings("unchecked")
    private static void age(SubagentTaskManager m, String taskId, long ageMs) throws Exception {
        Field tasksField = SubagentTaskManager.class.getDeclaredField("tasks");
        tasksField.setAccessible(true);
        var tasks = (Map<String, Object>) tasksField.get(m);
        Object task = tasks.get(taskId);
        assertNotNull(task, "task not found: " + taskId);
        Field finishedAt = task.getClass().getDeclaredField("finishedAt");
        finishedAt.setAccessible(true);
        finishedAt.setLong(task, System.currentTimeMillis() - ageMs);
    }

    // ── Ability 工具面 ──────────────────────────────────────────

    private static Ability.Bindings bindings() {
        return Ability.Bindings.of(Map.of("sessionId", SID, "account", "acc"));
    }

    private static ToolDef tool(SubagentAbility a, String name) {
        return a.tools(bindings()).stream().filter(t -> t.name().equals(name))
            .findFirst().orElseThrow(() -> new AssertionError("缺少工具 " + name));
    }

    private static JsonObject json(String raw) {
        return JsonUtils.parseObject(raw);
    }

    @Test
    void asyncToolsExposeReadOnlyAndTimeoutContract() {
        var ability = new SubagentAbility((p, s, a) ->
            SubagentResult.success("ok", 1, List.of("get_quote")));
        var tools = ability.tools(bindings());
        assertEquals(4, tools.size());
        assertEquals(List.of("task", "task_start", "task_wait", "task_stop"),
            tools.stream().map(ToolDef::name).toList());
        for (ToolDef t : tools) assertTrue(t.readOnly(), "必须只读: " + t.name());
        assertEquals(200_000L, tool(ability, "task").timeoutMs());
        assertEquals(200_000L, tool(ability, "task_wait").timeoutMs());
        assertEquals(5_000L, tool(ability, "task_start").timeoutMs());
        assertEquals(5_000L, tool(ability, "task_stop").timeoutMs());
    }

    @Test
    void asyncJsonHasStableFieldsAndSyncTaskHasEmptyTaskId() throws Exception {
        var ability = new SubagentAbility((p, s, a) ->
            SubagentResult.success("结论", 2, List.of("get_quote")));

        var startReply = tool(ability, "task_start")
            .executeReply(JsonUtils.parseObject("{\"prompt\":\"查估值\"}"));
        assertTrue(startReply.ok(), startReply.text());
        var started = json(startReply.text());
        String taskId = started.getString("taskId");
        assertFalse(taskId.isBlank());
        assertEquals("queued", started.getString("status"));
        assertEquals("", started.getString("answer"));
        assertEquals(0, started.getInt("turns"));
        assertEquals(List.of(), started.getArray("tools").toList());
        assertEquals("", started.getString("error"));

        var waited = json(tool(ability, "task_wait").execute(JsonUtils.parseObject(
            "{\"task_id\":\"" + taskId + "\",\"timeout_seconds\":5}")));
        assertEquals("success", waited.getString("status"));
        assertEquals("结论", waited.getString("answer"));
        assertEquals(2, waited.getInt("turns"));
        assertEquals(List.of("get_quote"), waited.getArray("tools").toList());
        assertEquals(taskId, waited.getString("taskId"));

        var stopped = json(tool(ability, "task_stop").execute(JsonUtils.parseObject(
            "{\"task_id\":\"" + taskId + "\"}")));
        assertEquals("success", stopped.getString("status"), "终态 stop 原样返回");

        var sync = json(tool(ability, "task").execute(JsonUtils.parseObject(
            "{\"prompt\":\"x\"}")));
        assertEquals("success", sync.getString("status"));
        assertEquals("", sync.getString("taskId"), "同步 task 不带 taskId");
    }

    @Test
    void waitSecondsAreClampedAndRunningReturnedOnTimeout() throws Exception {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var ability = new SubagentAbility(runner, manager);
        var startReply = tool(ability, "task_start")
            .executeReply(JsonUtils.parseObject("{\"prompt\":\"slow\"}"));
        String taskId = json(startReply.text()).getString("taskId");
        await(() -> runner.started.get() == 1, "开始执行");

        long began = System.currentTimeMillis();
        var waited = json(tool(ability, "task_wait").execute(JsonUtils.parseObject(
            "{\"task_id\":\"" + taskId + "\",\"timeout_seconds\":0}")));
        long elapsed = System.currentTimeMillis() - began;
        assertEquals("running", waited.getString("status"), "超时返回 running");
        assertTrue(elapsed < 3_500, "timeout_seconds=0 应被钳到 1s，实际 " + elapsed + "ms");

        runner.release.countDown();
        assertTrue(manager.wait(taskId, SID, 5_000).terminal());
    }

    // ── 同步 task / 只读画像回归 ────────────────────────────────

    @Test
    void syncTaskAndReadOnlyProfileDoNotRegress() {
        assertFalse(SubagentProfile.ABILITY_IDS.contains("subagent"), "禁止递归委派");
        assertTrue(SubagentProfile.DENIED_TOOLS.contains("backfill_data"));
        assertTrue(SubagentProfile.DENIED_TOOLS.contains("reflect_diagnosis"));
        assertTrue(SubagentProfile.SPEC.abilityIds().equals(SubagentProfile.ABILITY_IDS));

        var ability = new SubagentAbility((p, s, a) ->
            SubagentResult.success("ok", 1, List.of()));
        assertTrue(tool(ability, "task").readOnly());
        assertEquals(200_000L, tool(ability, "task").timeoutMs());
    }
}
