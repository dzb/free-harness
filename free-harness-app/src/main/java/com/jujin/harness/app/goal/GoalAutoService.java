package com.jujin.harness.app.goal;

import com.jujin.harness.app.chat.program.ProgramNotice;
import com.jujin.harness.app.chat.program.ProgramNoticeSink;
import com.jujin.harness.app.chat.program.ProgramSource;

import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.ProgramTask;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import com.jujin.harness.app.chat.session.ChatSessionRepository;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 目标自动推进运行时（Phase 5）：到点用正常 ChatAgent 轮次推进目标。
 *
 * <p>自己持有 {@link SessionProgramScheduler}，不与 LoopService 共用调度器
 * （否则两边的 claimDue 会互相抢任务）。预算/熔断在 store 锁内（updateAuto）
 * 基于最新目标判定：
 * <ul>
 *   <li>WAITING（审批挂起）→ 停用自动，等用户处理后 goal_auto 重开；</li>
 *   <li>SKIPPED（会话忙）→ 60s 后重试，不消耗轮次；</li>
 *   <li>成功/失败/取消 → 轮次 +1；连续失败、version 连续无变化、轮次或时长预算到限
 *       → 停用自动并把目标置 blocked（终态不动）；</li>
 *   <li>正常 → {@code nextRunAt = now + intervalMs}。</li>
 * </ul>
 */
public final class GoalAutoService {

    private static final Logger LOG = LoggerFactory.getLogger(GoalAutoService.class);

    /** SKIPPED 后重试延迟。 */
    public static final long SKIPPED_RETRY_MS = 60_000L;
    /** 每会话单槽：同一 taskId 再次登记即替换。 */
    static final String TASK_ID = "goal-auto";

    private final GoalStore goals;
    private final ProgramExecutor executor;
    private final Predicate<String> sessionExists;
    private final boolean enabled;
    private final LongSupplier clock;
    private final ExecutorService dispatch;
    private final SessionProgramScheduler scheduler;
    /** 终态通知出口（可空）；异常只告警。 */
    private final ProgramNoticeSink noticeSink;
    /** 去重键：同一 stopped 状态（startedAt+status）只通知一次。 */
    private final java.util.Map<String, String> lastNotified = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean stopped;

    @com.jujin.freeway.ioc.annotation.Inject
    public GoalAutoService(GoalStore goals, ProgramExecutor executor,
                           ChatSessionRepository sessions,
                           @com.jujin.freeway.ioc.annotation.Symbol("${goal.auto.enabled:true}")
                           boolean enabled, ProgramNoticeSink noticeSink) {
        this(goals, executor, sessionId -> sessions.userIdOf(sessionId) != null, enabled,
            System::currentTimeMillis, Executors.newVirtualThreadPerTaskExecutor(), noticeSink);
    }

    /** 测试/嵌入用：可控时钟、派发器与会话存在性判定。 */
    GoalAutoService(GoalStore goals, ProgramExecutor executor, Predicate<String> sessionExists,
                    boolean enabled, LongSupplier clock, ExecutorService dispatch) {
        this(goals, executor, sessionExists, enabled, clock, dispatch, null);
    }

    /** 测试/嵌入用：带通知出口。 */
    GoalAutoService(GoalStore goals, ProgramExecutor executor, Predicate<String> sessionExists,
                    boolean enabled, LongSupplier clock, ExecutorService dispatch,
                    ProgramNoticeSink noticeSink) {
        this.noticeSink = noticeSink;
        this.goals = Objects.requireNonNull(goals, "goals");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.sessionExists = Objects.requireNonNull(sessionExists, "sessionExists");
        this.enabled = enabled;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        this.scheduler = new SessionProgramScheduler(executor);
    }

    public boolean enabled() {
        return enabled;
    }

    public long now() {
        return clock.getAsLong();
    }

    /** 加载所有 auto.enabled 且 pursuing 的目标；无主/非 pursuing 的自动停用。 */
    public void start() {
        if (!enabled || stopped) return;
        long now = now();
        for (Goal goal : goals.all()) {
            GoalAutoState auto = goals.getAuto(goal.sessionId());
            if (!auto.enabled()) continue;
            if (!goal.active() || !sessionExists.test(goal.sessionId())) {
                goals.setAuto(goal.sessionId(), auto.stopped(now));
                LOG.info("[goal-auto] {}/{} 目标非 pursuing 或会话不存在，已停用",
                    goal.sessionId(), goal.id());
                continue;
            }
            String budget = budgetReason(auto, now);
            if (budget != null) {
                stopForBudget(goal.sessionId(), budget, now);
                continue;
            }
            long runAt = auto.nextRunAt() > 0 ? Math.max(auto.nextRunAt(), now) : now;
            scheduler.schedule(task(goal, runAt));
        }
    }

    /** goal_auto 开启后登记一次（不等待下一轮 start）。 */
    public void schedule(String sessionId) {
        if (!enabled || stopped) {
            if (sessionId != null) scheduler.cancel(sessionId, TASK_ID);
            return;
        }
        long now = now();
        if (!enabled) return;
        Goal goal = goals.get(sessionId);
        GoalAutoState auto = goals.getAuto(sessionId);
        if (goal == null || !goal.active() || !auto.enabled()
            || !sessionExists.test(sessionId)) {
            scheduler.cancel(sessionId, TASK_ID);
            return;
        }
        String budget = budgetReason(auto, now);
        if (budget != null) {
            stopForBudget(sessionId, budget, now);
            return;
        }
        long runAt = auto.nextRunAt() > 0 ? Math.max(auto.nextRunAt(), now) : now;
        scheduler.schedule(task(goal, runAt));
    }

    /** 领取到期任务并派发到虚拟线程。 */
    public void tick(long nowMillis) {
        if (!enabled || stopped || Thread.currentThread().isInterrupted()) return;
        List<ProgramTask> due = scheduler.claimDue(nowMillis);
        for (int i = 0; i < due.size(); i++) {
            if (stopped || Thread.currentThread().isInterrupted()) {
                for (int j = i; j < due.size(); j++) scheduler.schedule(due.get(j));
                break;
            }
            ProgramTask task = due.get(i);
            try {
                dispatch.execute(() -> runClaimed(task));
            } catch (RejectedExecutionException e) {
                if (stopped) {
                    scheduler.schedule(task);
                } else {
                    retryLater(task.sessionId(), nowMillis);
                }
            } catch (RuntimeException e) {
                LOG.warn("[goal-auto] 派发失败 {}: {}", task.sessionId(), e.getMessage());
                retryLater(task.sessionId(), nowMillis);
            }
        }
    }

    /** 停止派发（容器 stop）：中断在途轮次，不再领取。幂等。 */
    public void stop() {
        stopped = true;
        dispatch.shutdownNow();
    }

    /** 执行一条已领取的轮次（包内可见：测试同步调用）。 */
    void runClaimed(ProgramTask claimed) {
        String sessionId = claimed.sessionId();
        long now = now();
        if (!enabled) return;
        Goal goal = goals.get(sessionId);
        GoalAutoState auto = goals.getAuto(sessionId);
        if (goal == null || !goal.active() || !auto.enabled()
            || !sessionExists.test(sessionId)) {
            // 自动轮待执行期间目标已被手动达成：停止自动并补一条终态通知。
            // 用户手动停止 auto（enabled=false）不走这里。
            if (goal != null && auto.enabled() && goal.status() == GoalStatus.ACHIEVED
                    && sessionExists.test(sessionId) && !stopped) {
                notifyStop(sessionId, goal, auto, ProgramResult.success(""), "", false);
            }
            goals.updateAuto(sessionId, cur -> cur.stopped(now));
            return;
        }
        String budget = budgetReason(auto, now);
        if (budget != null) {
            stopForBudget(sessionId, budget, now);
            return;
        }
        var marked = goals.updateAuto(sessionId, cur -> running(cur, now));
        if (!marked.ok()) {
            // 目标在执行前被删除/改动：不再发起一轮
            LOG.info("[goal-auto] {} 无法标记 running（{}），跳过", sessionId, marked.error());
            return;
        }

        ProgramResult result;
        try {
            result = executor.execute(task(goal, now));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = ProgramResult.cancelled("interrupted");
        } catch (Throwable t) {
            String message = t.getMessage();
            result = ProgramResult.failed(message == null || message.isBlank()
                ? t.getClass().getSimpleName() : message);
        }
        finish(sessionId, result);
    }

    /** 记录结果、判定预算/熔断并重排（读改写都在 store 锁内）。 */
    private void finish(String sessionId, ProgramResult result) {
        long now = now();
        String status = wire(result.status());
        String error = result.status() == ProgramResult.Status.SUCCESS ? "" : result.error();
        boolean alive = sessionExists.test(sessionId);
        var blockReasonRef = new java.util.concurrent.atomic.AtomicReference<String>();
        // 本次是否由 enabled→disabled 停止；用户运行中已停用时不得再发通知。
        boolean wasEnabled = goals.getAuto(sessionId).enabled();
        var userDisabledRef = new java.util.concurrent.atomic.AtomicBoolean();
        var saved = goals.updateAuto(sessionId, cur -> {
            if (!cur.enabled()) {                              // 用户已停用
                userDisabledRef.set(true);
                return cur;
            }
            Goal latest = goals.get(sessionId);
            if (latest == null) return cur.stopped(now);       // 目标被删除
            if (!latest.active()) return cur.stopped(now);     // 已达成/暂停/受阻
            if (!alive) return cur.stopped(now);               // 会话已删除

            if (result.status() == ProgramResult.Status.WAITING) {
                return record(cur, now, status, error, false, 0,
                    cur.roundsUsed(), cur.consecutiveErrors(), cur.stagnantRounds(),
                    cur.lastGoalVersion());
            }
            if (result.status() == ProgramResult.Status.SKIPPED) {
                if (cur.durationExhausted(now)) {
                    blockGoal(sessionId, "预算耗尽（达到时长上限）");
                    return record(cur, now, status, error, false, 0,
                        cur.roundsUsed(), cur.consecutiveErrors(), cur.stagnantRounds(),
                        cur.lastGoalVersion());
                }
                return record(cur, now, status, error, true, now + SKIPPED_RETRY_MS,
                    cur.roundsUsed(), cur.consecutiveErrors(), cur.stagnantRounds(),
                    cur.lastGoalVersion());
            }

            int rounds = cur.roundsUsed() + 1;
            int errors = result.status() == ProgramResult.Status.FAILED
                ? cur.consecutiveErrors() + 1 : 0;
            boolean progressed = latest.version() > cur.lastGoalVersion();
            int stagnant = progressed ? 0 : cur.stagnantRounds() + 1;
            long lastVersion = Math.max(cur.lastGoalVersion(), latest.version());

            if (result.status() == ProgramResult.Status.CANCELLED) {
                // 用户停止：停用自动，不把目标判为 blocked（可随时再开）
                return record(cur, now, status, error, false, 0, rounds, errors, stagnant,
                    lastVersion);
            }

            String blockReason = null;
            if (rounds >= cur.maxRounds()) {
                blockReason = "预算耗尽（达到 " + cur.maxRounds() + " 轮上限）";
            } else if (cur.durationExhausted(now)) {
                blockReason = "预算耗尽（达到时长上限）";
            } else if (errors >= cur.maxConsecutiveErrors()) {
                blockReason = "连续失败 " + errors + " 次，自动推进已停用";
            } else if (stagnant >= cur.maxStagnantRounds()) {
                blockReason = "连续 " + stagnant + " 轮无进展（goal 未更新），自动推进已停用";
            }
            if (blockReason != null) {
                blockReasonRef.set(blockReason);
                blockGoal(sessionId, blockReason);
            }
            boolean keep = blockReason == null;
            return record(cur, now, status, error, keep, keep ? now + cur.intervalMs() : 0,
                rounds, errors, stagnant, lastVersion);
        });

        if (!saved.ok()) {
            LOG.info("[goal-auto] {}/{} 结果落盘失败: {}", sessionId, "goal", saved.error());
            return;
        }
        if (stopped) return; // 容器/服务已停：结果已落盘，不再登记下一轮
        GoalAutoState auto = saved.auto();
        if (auto.enabled()) {
            lastNotified.remove(sessionId);   // 继续下一轮：不重置历史，仅允许下次停止再通知
        } else if (wasEnabled && !userDisabledRef.get()) {
            Goal latestForNotify = goals.get(sessionId);
            if (alive && latestForNotify != null) {
                notifyStop(sessionId, latestForNotify, auto, result, error,
                    blockReasonRef.get() != null
                        || GoalAutoState.STATUS_BUDGET_EXHAUSTED.equals(auto.lastStatus()));
            }
        }
        if (auto.enabled() && auto.nextRunAt() > 0) {
            Goal latest = goals.get(sessionId);
            if (latest != null && latest.active()) {
                scheduler.schedule(task(latest, auto.nextRunAt()));
                return;
            }
        }
        scheduler.cancel(sessionId, TASK_ID);
    }

    /** 派发失败兜底：60s 后重试（不消耗轮次）。 */
    private void retryLater(String sessionId, long now) {
        var saved = goals.updateAuto(sessionId, cur -> cur.enabled()
            ? record(cur, now, GoalAutoState.STATUS_SKIPPED, "dispatch_failed", true,
                now + SKIPPED_RETRY_MS, cur.roundsUsed(), cur.consecutiveErrors(),
                cur.stagnantRounds(), cur.lastGoalVersion())
            : cur);
        if (saved.ok() && saved.auto().enabled() && saved.auto().nextRunAt() > 0) {
            Goal latest = goals.get(sessionId);
            if (latest != null && latest.active()) {
                scheduler.schedule(task(latest, saved.auto().nextRunAt()));
            }
        }
    }

    /** 执行前发现预算已耗尽：不发起这一轮，停用自动并置 blocked。 */
    private void stopForBudget(String sessionId, String reason, long now) {
        blockGoal(sessionId, reason);
        var saved = goals.updateAuto(sessionId, cur -> record(cur, now,
            GoalAutoState.STATUS_BUDGET_EXHAUSTED, reason, false, 0,
            cur.roundsUsed(), cur.consecutiveErrors(), cur.stagnantRounds(),
            cur.lastGoalVersion()));
        if (!saved.ok()) {
            LOG.warn("[goal-auto] {} 预算停用落盘失败: {}", sessionId, saved.error());
            scheduler.cancel(sessionId, TASK_ID);
            return;
        }
        Goal latest = goals.get(sessionId);
        if (latest != null) {
            notifyStop(sessionId, latest, saved.auto(),
                new ProgramResult(ProgramResult.Status.FAILED, "", reason), reason, true);
        }
        scheduler.cancel(sessionId, TASK_ID);
    }

    /** 自动推进停止/终态通知：按最新 goal + auto 停止原因，同一状态只发一次。 */
    private void notifyStop(String sessionId, Goal goal, GoalAutoState auto,
                            ProgramResult result, String error,
                            boolean autoStoppedForLimit) {
        if (noticeSink == null) return;
        ProgramNotice.Status status;
        String title;
        String summary;
        if (result.status() == ProgramResult.Status.WAITING
                || GoalAutoState.STATUS_WAITING.equals(auto.lastStatus())) {
            status = ProgramNotice.Status.WAITING;
            title = "目标自动推进等待中";
            summary = error;
        } else if (result.status() == ProgramResult.Status.CANCELLED) {
            status = ProgramNotice.Status.CANCELLED;
            title = "目标自动推进已取消";
            summary = result.error().isBlank() ? error : result.error();
        } else if (goal.status() == GoalStatus.ACHIEVED) {
            status = ProgramNotice.Status.SUCCESS;
            title = "目标已达成";
            summary = goal.statusReason().isBlank() ? goal.lastResult() : goal.statusReason();
        } else if (goal.status() == GoalStatus.BLOCKED) {
            if (!autoStoppedForLimit) return;   // 普通对话手动置 blocked：不通知
            status = ProgramNotice.Status.BLOCKED;
            title = "目标自动推进受阻";
            summary = goal.statusReason().isBlank() ? error : goal.statusReason();
        } else {
            return;   // 用户手动停用/目标删除等：不通知
        }
        String key = auto.startedAt() + "|" + status.wire();
        if (key.equals(lastNotified.get(sessionId))) return;
        lastNotified.put(sessionId, key);
        try {
            noticeSink.emit(new ProgramNotice("pn-goal-" + goal.id(), sessionId,
                ProgramSource.GOAL, goal.id(), status, title,
                summary == null ? "" : summary, System.currentTimeMillis(), 0L));
        } catch (Throwable t) {
            LOG.warn("[goal-auto] {} 通知发送失败（忽略）: {}", sessionId, t.getMessage());
        }
    }

    /** 预算/熔断停止自动时尽力把目标置 blocked（终态/已非 pursuing 不动）。 */
    private void blockGoal(String sessionId, String reason) {
        Goal latest = goals.get(sessionId);
        if (latest == null || !latest.active()) return;
        var outcome = goals.update(sessionId, new GoalStore.Patch(
            GoalStatus.BLOCKED, null, null, null, reason));
        if (!outcome.ok()) {
            LOG.warn("[goal-auto] {} 置 blocked 失败（忽略）: {}", sessionId, outcome.error());
        }
    }

    private static String budgetReason(GoalAutoState auto, long now) {
        if (auto.roundsUsed() >= auto.maxRounds()) {
            return "预算耗尽（达到 " + auto.maxRounds() + " 轮上限）";
        }
        if (auto.durationExhausted(now)) {
            return "预算耗尽（达到时长上限）";
        }
        return null;
    }

    private static GoalAutoState running(GoalAutoState cur, long now) {
        return new GoalAutoState(cur.enabled(), cur.intervalMs(), cur.maxRounds(),
            cur.roundsUsed(), cur.maxDurationMs(), cur.startedAt(), cur.deadlineAt(),
            cur.nextRunAt(), now, cur.consecutiveErrors(), cur.maxConsecutiveErrors(),
            cur.stagnantRounds(), cur.maxStagnantRounds(), cur.lastGoalVersion(),
            GoalAutoState.STATUS_RUNNING, cur.lastError());
    }

    private static GoalAutoState record(GoalAutoState cur, long now, String status, String error,
                                        boolean keepEnabled, long nextRunAt, int roundsUsed,
                                        int consecutiveErrors, int stagnantRounds,
                                        long lastGoalVersion) {
        return new GoalAutoState(keepEnabled, cur.intervalMs(), cur.maxRounds(), roundsUsed,
            cur.maxDurationMs(), cur.startedAt(), cur.deadlineAt(), nextRunAt, now,
            consecutiveErrors, cur.maxConsecutiveErrors(), stagnantRounds,
            cur.maxStagnantRounds(), lastGoalVersion, status, error);
    }

    private static ProgramTask task(Goal goal, long runAt) {
        return new ProgramTask(TASK_ID, goal.sessionId(), ProgramSource.GOAL,
            prompt(goal), runAt, Map.of());
    }

    /** 后台轮提示：前缀稳定，目标上下文在尾部。 */
    static String prompt(Goal goal) {
        return "你正在后台自动推进当前会话目标。请直接调用工具推进，并在本轮结束前用 goal_update "
            + "写回 progress 与 next_step；达成时把 status 置为 achieved，被外部条件或用户决策阻塞时"
            + "置为 blocked 并写 reason。若已启用目标验证器，完成前会先运行它：验证失败时按返回的原因修复后重试，"
            + "不要绕过验证或反复硬置 achieved。不要空喊完成，也不要重复已完成的工作。\n\n"
            + goal.renderPrompt();
    }

    private static String wire(ProgramResult.Status status) {
        return switch (status) {
            case SUCCESS -> GoalAutoState.STATUS_SUCCESS;
            case SKIPPED -> GoalAutoState.STATUS_SKIPPED;
            case WAITING -> GoalAutoState.STATUS_WAITING;
            case FAILED -> GoalAutoState.STATUS_FAILED;
            case CANCELLED -> GoalAutoState.STATUS_CANCELLED;
        };
    }
}
