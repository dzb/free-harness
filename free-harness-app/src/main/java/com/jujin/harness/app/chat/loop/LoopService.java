package com.jujin.harness.app.chat.loop;

import com.jujin.harness.app.chat.program.ProgramNotice;
import com.jujin.harness.app.chat.program.ProgramNoticeSink;
import com.jujin.harness.app.chat.program.ProgramSource;

import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramScheduler;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.ProgramTask;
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
 * 会话 Loop 运行时：登记到 {@link ProgramScheduler}、tick 领取到期任务、异步执行并重排。
 *
 * <p>执行一次 = 一个 ChatAgent 轮次。完成后的调度（全部在 store 锁内基于最新任务计算）：
 * <ul>
 *   <li>会话已删除 → 结束（不重排，即使执行失败）；</li>
 *   <li>WAITING（审批挂起/未决审批）→ {@code enabled=false, nextRunAt=0}，等用户处理后
 *       用 loop_update 重新启用；</li>
 *   <li>SKIPPED（会话忙但无审批）→ 60s 后重试；</li>
 *   <li>interval 任务（成功/失败/取消）→ {@code now + intervalMs}；</li>
 *   <li>一次性任务 → {@code enabled=false, nextRunAt=0}；</li>
 *   <li>执行期间任务被删除/停用 → 不复活、不重排。</li>
 * </ul>
 * tick 只做领取与派发；{@link #stop()} 关闭派发执行器（容器 stop 时调用）。
 */
public final class LoopService {

    private static final Logger LOG = LoggerFactory.getLogger(LoopService.class);

    /** SKIPPED 后重试延迟。 */
    public static final long SKIPPED_RETRY_MS = 60_000L;

    private final LoopTaskStore store;
    private final ProgramScheduler scheduler;
    private final ProgramExecutor executor;
    private final Predicate<String> sessionExists;
    private final boolean enabled;
    private final LongSupplier clock;
    private final ExecutorService dispatch;
    /** 终态通知出口（可空）；异常只告警，不影响调度。 */
    private final ProgramNoticeSink noticeSink;
    private volatile boolean stopped;

    /** 更新补丁：null = 不修改；{@code runNow} 覆盖下一次执行时间。 */
    public record Patch(String prompt, Long intervalMs, Boolean enabled, boolean runNow) {}

    @com.jujin.freeway.ioc.annotation.Inject
    public LoopService(LoopTaskStore store, ProgramScheduler scheduler,
                       ProgramExecutor executor, ChatSessionRepository sessions,
                       @com.jujin.freeway.ioc.annotation.Symbol("${chat.loop.enabled:true}")
                       boolean enabled, ProgramNoticeSink noticeSink) {
        this(store, scheduler, executor,
            sessionId -> sessions.userIdOf(sessionId) != null,
            enabled, System::currentTimeMillis, Executors.newVirtualThreadPerTaskExecutor(),
            noticeSink);
    }

    /** 兼容旧调用（无通知出口）。 */
    public LoopService(LoopTaskStore store, ProgramScheduler scheduler, ProgramExecutor executor,
                ChatSessionRepository sessions, boolean enabled) {
        this(store, scheduler, executor,
            sessionId -> sessions.userIdOf(sessionId) != null,
            enabled, System::currentTimeMillis, Executors.newVirtualThreadPerTaskExecutor(),
            null);
    }

    /**
     * 兼容旧测试调用：不判定会话存在性（一律视为存在），派发器用 {@link Executor} 包装。
     * 生产与需要无主会话语义的场景请用带 {@link Predicate} 的构造器。
     */
    LoopService(LoopTaskStore store, ProgramScheduler scheduler, ProgramExecutor executor,
                boolean enabled, LongSupplier clock, java.util.concurrent.Executor dispatch) {
        this(store, scheduler, executor, sessionId -> true, enabled, clock,
            asExecutorService(dispatch), null);
    }

    /** 测试/嵌入用：可控时钟、派发器与会话存在性判定。 */
    LoopService(LoopTaskStore store, ProgramScheduler scheduler, ProgramExecutor executor,
                Predicate<String> sessionExists, boolean enabled,
                LongSupplier clock, ExecutorService dispatch) {
        this(store, scheduler, executor, sessionExists, enabled, clock, dispatch, null);
    }

    /** 测试/嵌入用：带通知出口。 */
    LoopService(LoopTaskStore store, ProgramScheduler scheduler, ProgramExecutor executor,
                Predicate<String> sessionExists, boolean enabled,
                LongSupplier clock, ExecutorService dispatch, ProgramNoticeSink noticeSink) {
        this.noticeSink = noticeSink;
        this.store = Objects.requireNonNull(store, "store");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.sessionExists = Objects.requireNonNull(sessionExists, "sessionExists");
        this.enabled = enabled;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
    }

    public boolean enabled() {
        return enabled;
    }

    /** 调度器当前时间（能力层计算 run_now 用同一时钟）。 */
    public long now() {
        return clock.getAsLong();
    }

    /** 启动：加载 enabled 任务；无主会话直接停用，已过期任务按 now 补一次。 */
    public void start() {
        if (stopped) return;
        long now = now();
        for (LoopTask task : store.all()) {
            if (!task.enabled()) continue;
            if (!sessionExists.test(task.sessionId())) {
                var disabled = store.apply(task.sessionId(), task.id(),
                    cur -> cur.withSchedule(cur.intervalMs(), 0, false, now));
                scheduler.cancel(task.sessionId(), task.id());   // 撤销 create() 可能留下的登记
                if (!disabled.ok()) {
                    LOG.warn("[loop] 停用无主任务失败 {}/{}: {}", task.sessionId(), task.id(),
                        disabled.error());
                }
                LOG.info("[loop] {}/{} 的会话不存在，已停用", task.sessionId(), task.id());
                continue;
            }
            long runAt = task.nextRunAt() <= 0 ? now : Math.max(task.nextRunAt(), now);
            scheduler.schedule(toProgramTask(task, runAt));
        }
    }

    /** 领取到期任务并派发到异步执行器（tick 本身不执行任务）。 */
    public void tick(long nowMillis) {
        if (stopped || Thread.currentThread().isInterrupted()) return;
        List<ProgramTask> claimed = scheduler.claimDue(nowMillis);
        for (int i = 0; i < claimed.size(); i++) {
            if (stopped || Thread.currentThread().isInterrupted()) {
                // 停止/中断发生在领取之后：把这一批尚未派发的任务原样放回调度器
                for (int j = i; j < claimed.size(); j++) {
                    scheduler.schedule(claimed.get(j));
                }
                break;
            }
            ProgramTask task = claimed.get(i);
            try {
                dispatch.execute(() -> runClaimed(task));
            } catch (RejectedExecutionException e) {
                if (stopped) {
                    scheduler.schedule(task); // 停止中：放回，重启后由 start() 接管
                } else {
                    LOG.warn("[loop] 派发被拒 {}: {}", task.taskId(), e.getMessage());
                    retryLater(task.taskId(), task.sessionId(), nowMillis, "dispatch_failed");
                }
            } catch (RuntimeException e) {
                LOG.warn("[loop] 派发失败 {}: {}", task.taskId(), e.getMessage());
                retryLater(task.taskId(), task.sessionId(), nowMillis, "dispatch_failed");
            }
        }
    }

    /** 停止派发（容器 stop）：中断在途任务，不再领取新任务。幂等。 */
    public void stop() {
        stopped = true;
        dispatch.shutdownNow();
    }

    /** 执行一条已领取的任务并落结果/重排（包内可见：测试同步调用）。 */
    void runClaimed(ProgramTask claimed) {
        String sessionId = claimed.sessionId();
        String taskId = claimed.taskId();
        long started = now();
        var running = store.markRunning(sessionId, taskId, started);
        if (!running.ok()) {
            // 领取后、执行前被删除：不复活
            LOG.info("[loop] {}/{} 不可执行（{}），跳过", sessionId, taskId, running.error());
            return;
        }
        ProgramResult result;
        try {
            result = executor.execute(new ProgramTask(taskId, sessionId, ProgramSource.LOOP,
                running.task().prompt(), started, Map.of()));
            if (result == null) result = ProgramResult.failed("executor returned no result");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = ProgramResult.cancelled("interrupted");
        } catch (Throwable t) {
            String message = t.getMessage();
            result = ProgramResult.failed(message == null || message.isBlank()
                ? t.getClass().getSimpleName() : message);
        }
        finish(result, sessionId, taskId);
    }

    private void finish(ProgramResult result, String sessionId, String taskId) {
        long now = now();
        String status = wire(result.status());
        String error = result.status() == ProgramResult.Status.SUCCESS ? "" : result.error();
        boolean sessionAlive = sessionExists.test(sessionId);
        var userDisabledRef = new java.util.concurrent.atomic.AtomicBoolean();
        var saved = store.apply(sessionId, taskId, cur -> {
            if (!cur.enabled()) {
                userDisabledRef.set(true);   // 运行中被用户停用：不发终态通知
                return cur.withRun(now, status, error, 0, false, now);
            }
            long next;
            boolean keepEnabled;
            if (!sessionAlive) {
                // 会话已删除：不再重排（即使执行失败）
                next = 0;
                keepEnabled = false;
            } else if (result.status() == ProgramResult.Status.WAITING) {
                // 等用户处理审批后用 loop_update 重新启用
                next = 0;
                keepEnabled = false;
            } else if (result.status() == ProgramResult.Status.SKIPPED) {
                next = now + SKIPPED_RETRY_MS;
                keepEnabled = true;
            } else if (cur.intervalMs() > 0) {
                next = now + cur.intervalMs();
                keepEnabled = true;
            } else {
                next = 0; // 一次性任务：成功/失败/取消都是终态
                keepEnabled = false;
            }
            return cur.withRun(now, status, error, next, keepEnabled, now);
        });
        if (!saved.ok()) {
            LOG.info("[loop] {}/{} 结果落盘失败（可能已删除）: {}", sessionId, taskId, saved.error());
            return;
        }
        if (stopped) {
            // 容器关闭中：结果已落盘，但不再登记下一轮；重启后由 start() 接管
            return;
        }
        if (!userDisabledRef.get()) notifyIfNeeded(result, saved.task(), sessionAlive);
        if (saved.task().enabled() && saved.task().nextRunAt() > 0) {
            scheduler.schedule(toProgramTask(saved.task(), saved.task().nextRunAt()));
        } else {
            // WAITING/停用/一次性结束：撤销执行期间由 update 可能排下的新条目
            scheduler.cancel(sessionId, taskId);
        }
    }

    /** Loop 终态通知：一次性任务终态 / WAITING；周期任务的普通成功/失败不通知。 */
    private void notifyIfNeeded(ProgramResult result, LoopTask saved, boolean sessionAlive) {
        if (noticeSink == null || !sessionAlive) return;
        boolean waiting = result.status() == ProgramResult.Status.WAITING;
        boolean oneShotTerminal = saved.oneShot()
            && result.status() != ProgramResult.Status.SKIPPED
            && result.status() != ProgramResult.Status.WAITING;
        if (!waiting && !oneShotTerminal) return;
        ProgramNotice.Status status = switch (result.status()) {
            case SUCCESS -> ProgramNotice.Status.SUCCESS;
            case WAITING -> ProgramNotice.Status.WAITING;
            case CANCELLED -> ProgramNotice.Status.CANCELLED;
            default -> ProgramNotice.Status.FAILED;
        };
        String title = switch (result.status()) {
            case SUCCESS -> "循环任务完成";
            case WAITING -> "循环任务等待处理";
            case CANCELLED -> "循环任务已取消";
            default -> "循环任务失败";
        };
        String summary = result.error().isBlank() ? result.text() : result.error();
        try {
            noticeSink.emit(new ProgramNotice("pn-loop-" + saved.id(), saved.sessionId(),
                ProgramSource.LOOP, saved.id(), status, title, summary,
                System.currentTimeMillis(), 0L));
        } catch (Throwable t) {
            LOG.warn("[loop] {}/{} 通知发送失败（忽略）: {}", saved.sessionId(), saved.id(),
                t.getMessage());
        }
    }

    /** 派发失败兜底：把任务排到 60s 后（任务仍在 store 中才重排）。 */
    private void retryLater(String taskId, String sessionId, long now, String reason) {
        if (stopped) return;
        var saved = store.apply(sessionId, taskId, cur -> cur.enabled()
            ? cur.withRun(now, LoopTask.SKIPPED, reason, now + SKIPPED_RETRY_MS, true, now)
            : cur);
        if (saved.ok() && saved.task().enabled() && saved.task().nextRunAt() > 0) {
            scheduler.schedule(toProgramTask(saved.task(), saved.task().nextRunAt()));
        } else if (saved.ok()) {
            scheduler.cancel(sessionId, taskId);
        }
    }

    /** 新建任务；enabled 时立即登记。 */
    public LoopTaskStore.Outcome create(LoopTask task) {
        if (task != null && task.enabled() && task.nextRunAt() <= 0) {
            return new LoopTaskStore.Outcome(null, "启用任务必须有下次执行时间");
        }
        var outcome = store.create(task);
        if (outcome.ok() && task.enabled()) {
            scheduler.schedule(toProgramTask(task, task.nextRunAt()));
        }
        return outcome;
    }

    /** 更新任务并按新调度重排/取消（读改写全部在 store 锁内）。 */
    public LoopTaskStore.Outcome update(String sessionId, String taskId, Patch patch) {
        if (patch == null) return new LoopTaskStore.Outcome(null, "没有要更新的字段");
        if (patch.prompt() != null && patch.prompt().isBlank())
            return new LoopTaskStore.Outcome(null, "prompt 不能为空");
        if (patch.intervalMs() != null && patch.intervalMs() < 0)
            return new LoopTaskStore.Outcome(null, "intervalMs 不能为负");
        long now = now();
        var outcome = store.apply(sessionId, taskId, cur -> {
            String prompt = patch.prompt() != null ? patch.prompt().strip() : cur.prompt();
            long interval = patch.intervalMs() != null ? patch.intervalMs() : cur.intervalMs();
            boolean enabled = patch.enabled() != null ? patch.enabled() : cur.enabled();
            boolean intervalChanged = patch.intervalMs() != null
                && patch.intervalMs() != cur.intervalMs();
            boolean reenabled = enabled && !cur.enabled();
            long next = cur.nextRunAt();
            if (patch.runNow()) {
                next = now;
            } else if (enabled && (intervalChanged || reenabled)) {
                next = interval > 0 ? now + interval : now;
            }
            if (!enabled) next = 0;
            return cur.withPrompt(prompt, now).withSchedule(interval, next, enabled, now);
        });
        if (!outcome.ok()) return outcome;
        var task = outcome.task();
        if (task.enabled() && task.nextRunAt() > 0) {
            scheduler.schedule(toProgramTask(task, task.nextRunAt()));
        } else {
            scheduler.cancel(sessionId, taskId);
        }
        return outcome;
    }

    /** 删除任务并撤销调度；落盘失败返回错误（任务保留）。 */
    public LoopTaskStore.Outcome delete(String sessionId, String taskId) {
        var outcome = store.delete(sessionId, taskId);
        if (outcome.ok()) scheduler.cancel(sessionId, taskId);
        return outcome;
    }

    /** 当前会话任务（按创建顺序）。 */
    public List<LoopTask> list(String sessionId) {
        return store.list(sessionId);
    }

    public LoopTask get(String sessionId, String taskId) {
        return store.get(sessionId, taskId);
    }

    /** 非关闭式 Executor 包装：stop() 只停止派发，不尝试中断（测试兼容路径）。 */
    private static ExecutorService asExecutorService(java.util.concurrent.Executor executor) {
        if (executor instanceof ExecutorService es) return es;
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void execute(Runnable command) { executor.execute(command); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
                return true;
            }
        };
    }

    private static ProgramTask toProgramTask(LoopTask task, long runAt) {
        return new ProgramTask(task.id(), task.sessionId(), ProgramSource.LOOP,
            task.prompt(), runAt, Map.of());
    }

    private static String wire(ProgramResult.Status status) {
        return switch (status) {
            case SUCCESS -> LoopTask.SUCCESS;
            case SKIPPED -> LoopTask.SKIPPED;
            case WAITING -> LoopTask.WAITING;
            case FAILED -> LoopTask.FAILED;
            case CANCELLED -> LoopTask.CANCELLED;
        };
    }
}
