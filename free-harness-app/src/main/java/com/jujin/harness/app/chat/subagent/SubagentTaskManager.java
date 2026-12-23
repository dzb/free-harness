package com.jujin.harness.app.chat.subagent;

import com.jujin.harness.app.chat.program.ProgramNotice;
import com.jujin.harness.app.chat.program.ProgramNoticeSink;
import com.jujin.harness.app.chat.program.ProgramSource;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 异步只读子代理任务（C5）：task_start 立即返回，task_wait 阻塞等结果，task_stop 取消。
 *
 * <p>边界：每会话最多 {@value #MAX_TASKS_PER_SESSION} 个未终态任务、最多
 * {@value #MAX_CONCURRENT_PER_SESSION} 个并发执行；终态结果保留
 * {@value #RETENTION_MINUTES} 分钟后清理；纯内存、不跨重启、不绑定父 chat run。
 */
public final class SubagentTaskManager {

    public static final int MAX_TASKS_PER_SESSION = 8;
    public static final int MAX_CONCURRENT_PER_SESSION = 2;
    public static final long RESULT_RETENTION_MS = 30 * 60_000L;
    static final int RETENTION_MINUTES = 30;

    /** 任务状态（wire 名小写）。 */
    public enum Status { QUEUED, RUNNING, SUCCESS, FAILED, CANCELLED, TIMEOUT }

    /** start 结果：成功只有 taskId+queued。 */
    public record StartResult(String taskId, String status, String error) {
        public boolean ok() { return error == null; }
    }

    /** wait/stop 结果：status 为当前状态；result 仅终态有值。 */
    public record TaskResult(String taskId, String status, SubagentResult result, String error) {
        public boolean terminal() {
            return error == null && result != null && result.status() != null
                && !"running".equals(status) && !"queued".equals(status);
        }
    }

    private static final class Task {
        final String taskId;
        final String sessionId;
        final String accountId;
        final String prompt;
        final long createdAt;
        final CompletableFuture<SubagentResult> done = new CompletableFuture<>();
        volatile Status status = Status.QUEUED;
        volatile long startedAt;
        volatile long finishedAt;
        volatile SubagentResult result;
        volatile Future<?> future;

        Task(String taskId, String sessionId, String accountId, String prompt) {
            this.taskId = taskId;
            this.sessionId = sessionId;
            this.accountId = accountId;
            this.prompt = prompt;
            this.createdAt = System.currentTimeMillis();
        }

        boolean terminal() {
            return status != Status.QUEUED && status != Status.RUNNING;
        }
    }

    private final SubagentRunner runner;
    /** 终态通知出口（可空）；异常绝不影响任务终态。 */
    private final ProgramNoticeSink noticeSink;
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    /** 已清空会话：cancelSession 后到达的终态通知不得再写回收件箱。 */
    private final java.util.Set<String> closedSessions = ConcurrentHashMap.newKeySet();
    private final Object emitLock = new Object();
    private final Map<String, Semaphore> permits = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> activeCounts = new ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService executor;

    public SubagentTaskManager(SubagentRunner runner) {
        this(runner, null);
    }

    public SubagentTaskManager(SubagentRunner runner, ProgramNoticeSink noticeSink) {
        this(runner, noticeSink, null);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public SubagentTaskManager(SubagentRunner runner, ProgramNoticeSink noticeSink,
                               com.jujin.harness.app.BackgroundExecutor background) {
        this.runner = Objects.requireNonNull(runner, "runner");
        this.noticeSink = noticeSink;
        this.executor = background != null
            ? background : new com.jujin.harness.app.BackgroundExecutor();
    }

    /** 登记并异步启动；每会话上限内立即返回 queued。 */
    public StartResult start(String prompt, String sessionId, String accountId) {
        if (prompt == null || prompt.isBlank()) return new StartResult(null, "", "prompt 不能为空");
        if (sessionId == null || sessionId.isBlank()) {
            return new StartResult(null, "", "缺少会话上下文");
        }
        pruneExpired();
        synchronized (emitLock) {
            closedSessions.remove(sessionId);
        }
        synchronized (this) {
            var active = activeCounts.computeIfAbsent(sessionId, k -> new AtomicInteger());
            if (active.get() >= MAX_TASKS_PER_SESSION) {
                return new StartResult(null, "", "该会话子代理任务已达上限 "
                    + MAX_TASKS_PER_SESSION + " 个，请等待或先取消");
            }
            active.incrementAndGet();
            String taskId = "sub_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            var task = new Task(taskId, sessionId, accountId, prompt.strip());
            tasks.put(taskId, task);
            Semaphore semaphore = permits.computeIfAbsent(sessionId,
                k -> new Semaphore(MAX_CONCURRENT_PER_SESSION, true));
            task.future = executor.submit(() -> execute(task, semaphore));
            return new StartResult(taskId, wire(Status.QUEUED), null);
        }
    }

    /** 阻塞等待终态；超时返回当前 running 且不取消；未知/跨会话返回错误。 */
    public TaskResult wait(String taskId, String sessionId, long timeoutMs) {
        Task task = tasks.get(taskId);
        if (task == null) return new TaskResult(taskId, "", null, "任务不存在: " + taskId);
        if (sessionId == null || !task.sessionId.equals(sessionId)) {
            return new TaskResult(taskId, wire(task.status), null, "任务不属于当前会话: " + taskId);
        }
        try {
            SubagentResult r = timeoutMs <= 0 ? task.done.get()
                : task.done.get(timeoutMs, TimeUnit.MILLISECONDS);
            return new TaskResult(taskId, wire(task.status), r, null);
        } catch (TimeoutException e) {
            return new TaskResult(taskId, wire(task.status), null, null);   // 仍 running，不取消
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new TaskResult(taskId, wire(task.status), null, "等待被中断");
        } catch (ExecutionException e) {
            return new TaskResult(taskId, wire(task.status), null,
                e.getCause() == null ? "任务执行失败" : messageOf(e.getCause()));
        }
    }

    /** 停止任务：QUEUED 直接取消，RUNNING 中断执行线程；终态原样返回（幂等）。 */
    public TaskResult stop(String taskId, String sessionId) {
        Task task = tasks.get(taskId);
        if (task == null) return new TaskResult(taskId, "", null, "任务不存在: " + taskId);
        if (sessionId == null || !task.sessionId.equals(sessionId)) {
            return new TaskResult(taskId, wire(task.status), null, "任务不属于当前会话: " + taskId);
        }
        ProgramNotice notice;
        synchronized (task) {
            if (task.terminal()) return new TaskResult(taskId, wire(task.status), task.result, null);
            notice = finishCancelled(task, "用户取消");
            var f = task.future;
            if (f != null) f.cancel(true);
        }
        emit(notice);
        return new TaskResult(taskId, wire(task.status), task.result, null);
    }

    /** 取消某会话全部未终态任务（会话删除/清空时用）。 */
    public void cancelSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        var notices = new ArrayList<ProgramNotice>();
        for (Task task : tasks.values()) {
            if (!task.sessionId.equals(sessionId)) continue;
            synchronized (task) {
                if (!task.terminal()) {
                    var notice = finishCancelled(task, "会话已取消");
                    if (notice != null) notices.add(notice);
                }
                var f = task.future;
                if (f != null) f.cancel(true);
            }
        }
        // 取消通知先发（clearSession 随后会清空收件箱）；发完再闭锁会话，
        // 此后迟到的正常终态通知不得再写回。
        notices.forEach(this::emitDirect);
        synchronized (emitLock) {
            closedSessions.add(sessionId);
        }
    }

    /** 任务快照（测试/观测）。 */
    public TaskResult status(String taskId, String sessionId) {
        Task task = tasks.get(taskId);
        if (task == null) return new TaskResult(taskId, "", null, "任务不存在: " + taskId);
        if (sessionId == null || !task.sessionId.equals(sessionId)) {
            return new TaskResult(taskId, wire(task.status), null, "任务不属于当前会话: " + taskId);
        }
        return new TaskResult(taskId, wire(task.status), task.result, null);
    }

    /** 测试观测：当前未终态任务数。 */
    int activeCount(String sessionId) {
        return activeCounts.getOrDefault(sessionId, new AtomicInteger()).get();
    }

    private void execute(Task task, Semaphore semaphore) {
        boolean acquired = false;
        try {
            semaphore.acquire();
            acquired = true;
            synchronized (task) {
                if (task.terminal()) return;   // 排队期间被 stop
                task.status = Status.RUNNING;
                task.startedAt = System.currentTimeMillis();
            }
            SubagentResult result = runner.run(task.prompt, task.sessionId, task.accountId);
            emit(finish(task, result == null
                ? SubagentResult.failure("子代理没有返回结果") : result));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emit(finish(task, SubagentResult.cancelled("任务被中止")));
        } catch (Throwable t) {
            emit(finish(task, SubagentResult.failure(messageOf(t))));
        } finally {
            if (acquired) semaphore.release();
        }
    }

    /** 落终态并完成 future；返回终态通知（已终态则 null）。必须在 task 锁内调用。 */
    private ProgramNotice finish(Task task, SubagentResult result) {
        synchronized (task) {
            if (task.terminal()) return null;   // stop 已先落终态：不覆盖
            task.result = result;
            task.status = switch (result.status()) {
                case SUCCESS -> Status.SUCCESS;
                case CANCELLED -> Status.CANCELLED;
                case TIMEOUT -> Status.TIMEOUT;
                case FAILED -> Status.FAILED;
            };
            task.finishedAt = System.currentTimeMillis();
            releaseActive(task);
            task.done.complete(task.result);
            return noticeOf(task, result);
        }
    }

    /** 取消终态；返回通知（已终态则 null）。必须在 task 锁内调用。 */
    private ProgramNotice finishCancelled(Task task, String reason) {
        synchronized (task) {
            if (task.terminal()) return null;
            task.result = SubagentResult.cancelled(reason);
            task.status = Status.CANCELLED;
            task.finishedAt = System.currentTimeMillis();
            releaseActive(task);
            task.done.complete(task.result);
            return noticeOf(task, task.result);
        }
    }

    private void emit(ProgramNotice notice) {
        if (notice == null || noticeSink == null) return;
        synchronized (emitLock) {
            // 与 cancelSession 串行：清会话后迟到的终态通知直接丢弃，避免写回已删收件箱。
            if (closedSessions.contains(notice.sessionId())) return;
            emitDirect(notice);
        }
    }

    /** 取消通知走这里：允许在 closedSessions 标记前发出，随后 clearSession 清空。 */
    private void emitDirect(ProgramNotice notice) {
        if (notice == null || noticeSink == null) return;
        try {
            noticeSink.emit(notice);   // 异常绝不影响终态/等待结果
        } catch (Throwable ignored) {
            // sink 是旁路通知：失败不影响任务
        }
    }

    private static ProgramNotice noticeOf(Task task, SubagentResult result) {
        ProgramNotice.Status status = switch (task.status) {
            case SUCCESS -> ProgramNotice.Status.SUCCESS;
            case CANCELLED -> ProgramNotice.Status.CANCELLED;
            default -> ProgramNotice.Status.FAILED;
        };
        String title = switch (task.status) {
            case SUCCESS -> "子代理任务完成";
            case CANCELLED -> "子代理任务已取消";
            case TIMEOUT -> "子代理任务超时";
            default -> "子代理任务失败";
        };
        String body = result == null || result.answer().isBlank()
            ? (result == null ? "" : result.error()) : result.answer();
        if (result != null && result.ok()) {
            String tools = result.tools().isEmpty() ? "-" : String.join(",", result.tools());
            body = body + " · turns=" + result.turns() + " · tools=" + tools;
        }
        return new ProgramNotice("pn-" + task.taskId, task.sessionId, ProgramSource.SUBAGENT,
            task.taskId, status, title, body, task.finishedAt, 0L);
    }

    private void releaseActive(Task task) {
        var active = activeCounts.get(task.sessionId);
        if (active != null) active.updateAndGet(v -> Math.max(0, v - 1));
    }

    /** 清理超过保留期的终态任务（start 时调用）。 */
    private void pruneExpired() {
        long cutoff = System.currentTimeMillis() - RESULT_RETENTION_MS;
        for (Task task : new ArrayList<>(tasks.values())) {
            if (task.terminal() && task.finishedAt > 0 && task.finishedAt < cutoff) {
                tasks.remove(task.taskId, task);
            }
        }
    }

    private static String wire(Status status) {
        return status.name().toLowerCase(Locale.ROOT);
    }

    private static String messageOf(Throwable t) {
        return t.getMessage() == null || t.getMessage().isBlank()
            ? t.getClass().getSimpleName() : t.getMessage();
    }
}
