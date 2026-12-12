package com.jujin.harness.app.chat.program;

import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.chat.loop.LoopService;
import com.jujin.harness.app.chat.loop.LoopTask;
import com.jujin.harness.app.chat.loop.LoopTaskStore;
import com.jujin.harness.app.goal.Goal;
import com.jujin.harness.app.goal.GoalAutoService;
import com.jujin.harness.app.goal.GoalAutoState;
import com.jujin.harness.app.goal.GoalStatus;
import com.jujin.harness.app.goal.GoalStore;
import com.jujin.harness.app.goal.GoalAbility;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C7c 补充契约（LoopNoticeTest/GoalNoticeTest 之外）：
 * Loop 一次性终态/WAITING/SKIPPED/周期多轮/stopped/重复 finish、Goal 预算 stopForBudget 与
 * 重复通知、手动 achieved 不通知、Store close/open 语义、迟到 emit 丢弃。
 */
class ProgramNoticePhaseC7cTest {

    private final List<ProgramNotice> notices = new CopyOnWriteArrayList<>();
    private ProgramNoticeSink sink = notices::add;

    private static void runClaimed(Object service, ProgramTask task) throws Exception {
        Method m = service.getClass().getDeclaredMethod("runClaimed", ProgramTask.class);
        m.setAccessible(true);
        m.invoke(service, task);
    }

    private static ChatSessionStore sessions(String userId) {
        var s = new ChatSessionStore(false);
        s.createSession(userId, ChatSessionStore.DEFAULT_ACCOUNT);
        return s;
    }

    private static String newSid(ChatSessionStore sessions, String userId) {
        return sessions.createSession(userId, ChatSessionStore.DEFAULT_ACCOUNT);
    }

    // ── Loop ───────────────────────────────────────────────────

    private LoopService loop(ChatSessionStore sessions, ProgramExecutor executor) {
        var store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        return new LoopService(store, scheduler, executor, sessions, true, sink);
    }

    private static LoopTask loopTask(String sid, String id, long interval) {
        return new LoopTask(id, sid, "提示", interval, 0, true,
            1_000L, 1_000L, 0L, LoopTask.NEVER, "");
    }

    private static ProgramTask loopProgram(String sid, String id) {
        return new ProgramTask(id, sid, ProgramSource.LOOP, "提示", 0L, Map.of());
    }

    @Test
    void loopOneShotTerminalAndDuplicateFinish() throws Exception {
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        var service = loop(sessions, t -> ProgramResult.success("完成摘要"));
        var store = new LoopTaskStore();
        // 用同一 service 内部的 store 不可达：改为 create 通过反射拿字段
        var storeField = LoopService.class.getDeclaredField("store");
        storeField.setAccessible(true);
        store = (LoopTaskStore) storeField.get(service);
        assertTrue(store.create(loopTask(sid, "one", 0)).ok());
        runClaimed(service, loopProgram(sid, "one"));
        assertEquals(1, notices.size());
        assertEquals("pn-loop-one", notices.get(0).id());
        assertEquals("one", notices.get(0).taskId());
        assertEquals(ProgramSource.LOOP, notices.get(0).source());
        assertEquals(ProgramNotice.Status.SUCCESS, notices.get(0).status());
        assertTrue(notices.get(0).summary().contains("完成摘要"));
        // 重复执行（任务已 disabled）不得重复通知
        runClaimed(service, loopProgram(sid, "one"));
        assertEquals(1, notices.size());
        service.stop();
    }

    @Test
    void loopFailureCancelWaitingAndSkipped() throws Exception {
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");

        var fail = loop(sessions, t -> ProgramResult.failed("挂了"));
        var sf = LoopService.class.getDeclaredField("store");
        sf.setAccessible(true);
        ((LoopTaskStore) sf.get(fail)).create(loopTask(sid, "f", 0));
        runClaimed(fail, loopProgram(sid, "f"));
        assertEquals(ProgramNotice.Status.FAILED, notices.get(0).status());
        fail.stop();

        var cancel = loop(sessions, t -> ProgramResult.cancelled("用户停止"));
        ((LoopTaskStore) sf.get(cancel)).create(loopTask(sid, "c", 0));
        runClaimed(cancel, loopProgram(sid, "c"));
        assertEquals(ProgramNotice.Status.CANCELLED, notices.get(1).status());
        cancel.stop();

        var waiting = loop(sessions, t -> ProgramResult.waiting("等待审批"));
        var ws = (LoopTaskStore) sf.get(waiting);
        ws.create(loopTask(sid, "w", 60_000));
        runClaimed(waiting, loopProgram(sid, "w"));
        assertEquals(ProgramNotice.Status.WAITING, notices.get(2).status());
        assertFalse(ws.get(sid, "w").enabled(), "WAITING 必须停用等待用户处理");
        waiting.stop();

        var skipped = loop(sessions, t -> ProgramResult.skipped("busy"));
        var ss = (LoopTaskStore) sf.get(skipped);
        ss.create(loopTask(sid, "s", 0));
        runClaimed(skipped, loopProgram(sid, "s"));
        assertEquals(3, notices.size(), "one-shot SKIPPED 只重试不通知");
        assertTrue(ss.get(sid, "s").enabled(), "SKIPPED 应重试");
        skipped.stop();
    }

    @Test
    void loopPeriodicSuccessNeverNotifiesAcrossRounds() throws Exception {
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        var service = loop(sessions, t -> ProgramResult.success("ok"));
        var sf = LoopService.class.getDeclaredField("store");
        sf.setAccessible(true);
        var store = (LoopTaskStore) sf.get(service);
        store.create(loopTask(sid, "p", 60_000));

        runClaimed(service, loopProgram(sid, "p"));
        runClaimed(service, loopProgram(sid, "p"));
        runClaimed(service, loopProgram(sid, "p"));

        assertTrue(notices.isEmpty(), "周期成功不得通知");
        assertTrue(store.get(sid, "p").enabled());
        service.stop();
    }

    @Test
    void loopSinkExceptionAndStoppedContainerAndDeletedSession() throws Exception {
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        sink = n -> { throw new IllegalStateException("boom"); };
        var service = loop(sessions, t -> ProgramResult.success("ok"));
        var sf = LoopService.class.getDeclaredField("store");
        sf.setAccessible(true);
        var store = (LoopTaskStore) sf.get(service);
        store.create(loopTask(sid, "x", 0));
        runClaimed(service, loopProgram(sid, "x"));
        assertEquals(LoopTask.SUCCESS, store.get(sid, "x").lastStatus(), "sink 异常不影响结果");
        service.stop();

        // stop 后不再发通知
        notices.clear();
        sink = notices::add;
        var stopped = loop(sessions, t -> ProgramResult.success("ok"));
        var st = (LoopTaskStore) sf.get(stopped);
        st.create(loopTask(sid, "y", 0));
        stopped.stop();
        runClaimed(stopped, loopProgram(sid, "y"));
        assertTrue(notices.isEmpty(), "容器 stop 后不发送旁路通知");

        // 会话已删除：不通知
        var gone = loop(sessions, t -> ProgramResult.success("ok"));
        var gt = (LoopTaskStore) sf.get(gone);
        gt.create(loopTask("sess-gone", "z", 0));
        sessions.clearSession(sid);
        runClaimed(gone, loopProgram("sess-gone", "z"));
        assertTrue(notices.isEmpty() || notices.stream().noneMatch(n -> n.taskId().equals("z")));
        gone.stop();
    }

    @Test
    void loopClosedSessionDropsLateEmit() throws Exception {
        var inbox = new ProgramInboxStore();
        sink = inbox;
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        var service = loop(sessions, t -> ProgramResult.success("ok"));
        var sf = LoopService.class.getDeclaredField("store");
        sf.setAccessible(true);
        ((LoopTaskStore) sf.get(service)).create(loopTask(sid, "late", 0));

        inbox.closeSession(sid);
        runClaimed(service, loopProgram(sid, "late"));

        assertTrue(inbox.list(sid, false).isEmpty(), "closed 会话的迟到通知必须丢弃");
        service.stop();
    }

    // ── Goal ───────────────────────────────────────────────────

    private static GoalAutoState enabled(int maxRounds, int maxStagnant, int roundsUsed,
                                         long maxDurationMs, long startedAt, long deadlineAt,
                                         long nextRunAt, long goalVersion) {
        return new GoalAutoState(true, 300_000, maxRounds, roundsUsed, maxDurationMs,
            startedAt, deadlineAt, nextRunAt, 0, 0, 3, 0, maxStagnant,
            goalVersion, GoalAutoState.STATUS_NEVER, "");
    }

    @Test
    void goalAchievedAndContinuingRounds() throws Exception {
        var goals = new GoalStore();
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        assertTrue(goals.create(sid, "目标", "").ok());
        Goal goal = goals.get(sid);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        // 前两轮成功继续；第三轮在 executor 内把目标置 achieved（真实 auto 流程）
        ProgramExecutor executor = task -> {
            if (calls.incrementAndGet() >= 3) {
                goals.update(sid, new GoalStore.Patch(GoalStatus.ACHIEVED, null, null,
                    "结论", "完成"));
            }
            return ProgramResult.success("ok");
        };
        var service = new GoalAutoService(goals, executor, sessions, true, sink);
        goals.setAuto(sid, enabled(10, 3, 0, 0, 0, 0, 0, goal.version()));
        var task = new ProgramTask("goal-auto", sid, ProgramSource.GOAL, "推进", 0L, Map.of());

        runClaimed(service, task);
        runClaimed(service, task);
        assertTrue(notices.isEmpty(), "自动继续下一轮不通知");
        assertTrue(goals.getAuto(sid).enabled());

        runClaimed(service, task);
        assertEquals(1, notices.size());
        assertEquals(ProgramNotice.Status.SUCCESS, notices.get(0).status());
        assertEquals("pn-goal-" + goal.id(), notices.get(0).id());
        assertEquals(ProgramSource.GOAL, notices.get(0).source());
        // 重复 finish 不重复通知（auto 已停用 + lastNotified）
        runClaimed(service, task);
        assertEquals(1, notices.size());
        service.stop();
    }

    @Test
    void goalBudgetStopForBudgetNotifiesOnce() throws Exception {
        var goals = new GoalStore();
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        assertTrue(goals.create(sid, "目标", "").ok());
        Goal goal = goals.get(sid);
        // roundsUsed 已达上限：runClaimed 走 stopForBudget，而非 finish
        goals.setAuto(sid, enabled(1, 3, 1, 0, 0, 0, 0, goal.version()));

        var service = new GoalAutoService(goals, task -> ProgramResult.success("ok"),
            sessions, true, sink);
        var task = new ProgramTask("goal-auto", sid,
            ProgramSource.GOAL, "推进", 0L, Map.of());
        runClaimed(service, task);
        assertEquals(1, notices.size());
        assertEquals(ProgramNotice.Status.BLOCKED, notices.get(0).status());
        assertTrue(notices.get(0).summary().contains("预算"), notices.get(0).summary());
        assertEquals(GoalStatus.BLOCKED, goals.get(sid).status());
        assertFalse(goals.getAuto(sid).enabled());

        runClaimed(service, task);
        assertEquals(1, notices.size(), "预算停止只通知一次");
        service.stop();
    }

    @Test
    void goalStagnantAndWaitingAndCancelled() throws Exception {
        // 停滞 → blocked
        var goals = new GoalStore();
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        goals.create(sid, "目标", "");
        Goal goal = goals.get(sid);
        var stalled = new GoalAutoService(goals, task -> ProgramResult.success("no progress"),
            sessions, true, sink);
        goals.setAuto(sid, enabled(10, 1, 0, 0, 0, 0, 0, goal.version()));
        runClaimed(stalled, new ProgramTask("goal-auto", sid,
            ProgramSource.GOAL, "推进", 0L, Map.of()));
        assertEquals(1, notices.size());
        assertEquals(ProgramNotice.Status.BLOCKED, notices.get(0).status());
        stalled.stop();

        // waiting
        var goals2 = new GoalStore();
        String sid2 = newSid(sessions, "local2");
        goals2.create(sid2, "目标2", "");
        var waiting = new GoalAutoService(goals2, task -> ProgramResult.waiting("审批"),
            sessions, true, sink);
        goals2.setAuto(sid2, enabled(10, 3, 0, 0, 0, 0, 0, goals2.get(sid2).version()));
        runClaimed(waiting, new ProgramTask("goal-auto", sid2,
            ProgramSource.GOAL, "推进", 0L, Map.of()));
        assertEquals(ProgramNotice.Status.WAITING, notices.get(1).status());
        assertFalse(goals2.getAuto(sid2).enabled());
        waiting.stop();

        // cancelled：goal 仍 pursuing，auto 停用
        var goals3 = new GoalStore();
        String sid3 = newSid(sessions, "local3");
        goals3.create(sid3, "目标3", "");
        var cancelled = new GoalAutoService(goals3, task -> ProgramResult.cancelled("用户停止"),
            sessions, true, sink);
        goals3.setAuto(sid3, enabled(10, 3, 0, 0, 0, 0, 0, goals3.get(sid3).version()));
        runClaimed(cancelled, new ProgramTask("goal-auto", sid3,
            ProgramSource.GOAL, "推进", 0L, Map.of()));
        assertEquals(ProgramNotice.Status.CANCELLED, notices.get(2).status());
        assertFalse(goals3.getAuto(sid3).enabled());
        assertEquals(GoalStatus.PURSUING, goals3.get(sid3).status());
        cancelled.stop();
    }

    @Test
    void goalManualAchievedDoesNotNotify() throws Exception {
        var goals = new GoalStore();
        String sid = "s-manual";
        goals.create(sid, "目标", "");
        var ability = new GoalAbility(goals);
        var tool = ability.tools(com.jujin.harness.agent.ability.Ability.Bindings.of(
                Map.of("sessionId", sid))).stream()
            .filter(t -> t.name().equals("goal_update")).findFirst().orElseThrow();
        var reply = tool.executeReply(com.jujin.freeway.commons.json.JsonUtils.parseObject(
            "{\"status\":\"achieved\"}"));
        assertTrue(reply.ok(), reply.text());
        assertEquals(GoalStatus.ACHIEVED, goals.get(sid).status());
        assertTrue(notices.isEmpty(), "普通对话手动达成不发送后台通知");
    }

    @Test
    void goalSinkExceptionAndDeletedSession() throws Exception {
        var goals = new GoalStore();
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        goals.create(sid, "目标", "");
        sink = n -> { throw new IllegalStateException("boom"); };
        var service = new GoalAutoService(goals, task -> ProgramResult.success("ok"),
            sessions, true, sink);
        goals.setAuto(sid, enabled(1, 3, 0, 0, 0, 0, 0, goals.get(sid).version()));
        runClaimed(service, new ProgramTask("goal-auto", sid,
            ProgramSource.GOAL, "推进", 0L, Map.of()));
        assertEquals(GoalStatus.BLOCKED, goals.get(sid).status(), "sink 异常不影响预算停止");
        service.stop();

        // 会话删除：不通知
        notices.clear();
        sink = notices::add;
        var goals2 = new GoalStore();
        String sid2 = newSid(sessions, "local2");
        goals2.create(sid2, "目标2", "");
        var deleted = new GoalAutoService(goals2, task -> ProgramResult.success("ok"),
            sessions, true, sink);
        goals2.setAuto(sid2, enabled(10, 3, 0, 0, 0, 0, 0, goals2.get(sid2).version()));
        sessions.clearSession(sid2);
        runClaimed(deleted, new ProgramTask("goal-auto", sid2,
            ProgramSource.GOAL, "推进", 0L, Map.of()));
        assertTrue(notices.isEmpty());
        deleted.stop();
    }

    @Test
    void goalClosedSessionDropsLateEmit() throws Exception {
        var inbox = new ProgramInboxStore();
        sink = inbox;
        var goals = new GoalStore();
        var sessions = sessions("local");
        String sid = newSid(sessions, "local");
        goals.create(sid, "目标", "");
        var service = new GoalAutoService(goals, task -> ProgramResult.success("no progress"),
            sessions, true, sink);
        goals.setAuto(sid, enabled(1, 3, 0, 0, 0, 0, 0, goals.get(sid).version()));

        inbox.closeSession(sid);
        runClaimed(service, new ProgramTask("goal-auto", sid,
            ProgramSource.GOAL, "推进", 0L, Map.of()));

        assertTrue(inbox.list(sid, false).isEmpty(), "closed 会话的迟到目标通知必须丢弃");
        service.stop();
    }

    // ── Store close/open ──────────────────────────────────────

    @Test
    void storeCloseOpenSemantics() {
        var s = new ProgramInboxStore();
        long now = System.currentTimeMillis();
        var first = s.record("s1", new ProgramNotice("pn-a", "s1", ProgramSource.LOOP, "a",
            ProgramNotice.Status.SUCCESS, "A", "x", now, 0)).notice();

        s.closeSession("s1");
        s.emit(new ProgramNotice("pn-b", "s1", ProgramSource.LOOP, "b",
            ProgramNotice.Status.SUCCESS, "B", "x", now + 1, 0));
        assertEquals(1, s.list("s1", false).size(), "close 后 emit 丢弃，已有通知保留");
        assertEquals(1, s.unread("s1"));

        // 其它会话不受影响
        s.emit(new ProgramNotice("pn-c", "s2", ProgramSource.LOOP, "c",
            ProgramNotice.Status.SUCCESS, "C", "x", now, 0));
        assertEquals(1, s.list("s2", false).size());

        s.openSession("s1");
        s.emit(new ProgramNotice("pn-b", "s1", ProgramSource.LOOP, "b",
            ProgramNotice.Status.SUCCESS, "B", "x", now + 2, 0));
        assertEquals(2, s.list("s1", false).size(), "open 后恢复接收");

        s.closeSession("s1");
        s.clear("s1");
        s.emit(new ProgramNotice("pn-d", "s1", ProgramSource.LOOP, "d",
            ProgramNotice.Status.SUCCESS, "D", "x", now + 3, 0));
        assertTrue(s.list("s1", false).isEmpty(), "close→clear 后迟到 emit 不得复活");

        // close 不删除已有通知（那是 clear 的职责）
        s.openSession("s1");
        s.record("s1", new ProgramNotice("pn-e", "s1", ProgramSource.LOOP, "e",
            ProgramNotice.Status.SUCCESS, "E", "x", now + 4, 0));
        s.closeSession("s1");
        assertEquals(1, s.list("s1", false).size());
        assertTrue(s.unread("s1") == 1);
    }

    @Test
    void c7cDoesNotAddTools() {
        var ability = new GoalAbility(new GoalStore());
        assertEquals(6, ability.tools(com.jujin.harness.agent.ability.Ability.Bindings.of(
            Map.of("sessionId", "s1"))).size(), "Goal 工具面不变（goal_validate 已在 C6）");
        // Loop/Goal 服务不是 Ability；无需断言工具注册
        assertTrue(notices.isEmpty());
    }
}
