package com.jujin.harness.app.chat.program;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内存版 {@link ProgramScheduler}：任务一次性到期，执行前即从调度器移除。
 *
 * <p>任务键是 {@code (sessionId, taskId)}，不同会话可以复用同一个 taskId：
 * 同一会话同一 id 再次登记为替换，不同会话互不影响。取消只作用于尚未执行的
 * pending 任务；执行中的轮次由 ChatRunCoordinator / ChatSessionRuns 负责停止。
 * 执行器返回 {@code CANCELLED}、置中断或抛 {@link InterruptedException} 时，
 * 当前结果保留并停止本批，剩余到期任务留在 pending。
 *
 * <p>线程安全靠两件事：任务表是 {@link ConcurrentHashMap}；每个条目自带认领标记，
 * 同一条目只可能被一个 {@link #tick(long)} 取走（认领成功且仍未被替换/取消），
 * 因此并发 tick 不会让同一任务执行两次。不同任务在并发 tick 之间仍可并行，
 * 单个 tick 内部按 runAt 升序串行执行。
 *
 * <p>调度器不负责重排、持久化和忙态判断：执行结果原样交给调用方，
 * 周期重排由上层 Loop 在拿到 {@link ProgramRun} 后自行重新 {@link #schedule}。
 */
public final class SessionProgramScheduler implements ProgramScheduler {

    private static final Comparator<ProgramTask> ORDER = Comparator
        .comparingLong(ProgramTask::runAt)
        .thenComparing(ProgramTask::sessionId)
        .thenComparing(ProgramTask::taskId);

    private static final Comparator<Entry> ENTRY_ORDER = Comparator.comparing(Entry::task, ORDER);

    private final ConcurrentHashMap<Key, Entry> tasks = new ConcurrentHashMap<>();
    private final ProgramExecutor executor;

    public SessionProgramScheduler(ProgramExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    @Override
    public void schedule(ProgramTask task) {
        Objects.requireNonNull(task, "task");
        tasks.put(new Key(task.sessionId(), task.taskId()), new Entry(task));
    }

    @Override
    public boolean cancel(String sessionId, String taskId) {
        if (sessionId == null || taskId == null) {
            return false;
        }
        return tasks.remove(new Key(sessionId, taskId)) != null;
    }

    @Override
    public void cancelSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        tasks.values().removeIf(entry -> entry.task().sessionId().equals(sessionId));
    }

    @Override
    public List<ProgramTask> pending(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        return tasks.values().stream()
            .map(Entry::task)
            .filter(task -> task.sessionId().equals(sessionId))
            .sorted(ORDER)
            .toList();
    }

    @Override
    public List<ProgramTask> claimDue(long nowMillis) {
        List<Entry> due = dueEntries(nowMillis);
        List<ProgramTask> claimed = new ArrayList<>(due.size());
        for (Entry entry : due) {
            if (Thread.currentThread().isInterrupted()) {
                break; // 已中断：不再认领，未取走的任务留在 pending
            }
            if (!entry.claim()) {
                continue; // 已被另一个并发 tick/claim 取走
            }
            if (!tasks.remove(entry.key(), entry)) {
                continue; // 认领期间被 cancel 或同键替换
            }
            claimed.add(entry.task());
        }
        return claimed;
    }

    /** 当前到期条目快照，按 runAt 升序。 */
    private List<Entry> dueEntries(long nowMillis) {
        List<Entry> due = new ArrayList<>();
        for (Entry entry : tasks.values()) {
            if (entry.task().runAt() <= nowMillis) {
                due.add(entry);
            }
        }
        due.sort(ENTRY_ORDER);
        return due;
    }

    @Override
    public List<ProgramRun> tick(long nowMillis) {
        List<Entry> due = dueEntries(nowMillis);

        List<ProgramRun> runs = new ArrayList<>(due.size());
        for (Entry entry : due) {
            if (Thread.currentThread().isInterrupted()) {
                break; // 已被中断：不认领、不执行，全部留在 pending
            }
            if (!entry.claim()) {
                continue; // 已被另一个并发 tick 认领
            }
            if (!tasks.remove(entry.key(), entry)) {
                continue; // 认领期间被 cancel 或同键替换
            }
            ProgramTask task = entry.task();
            try {
                ProgramResult result = executor.execute(task);
                ProgramResult mapped = result == null
                    ? ProgramResult.failed("executor returned no result")
                    : result;
                runs.add(new ProgramRun(task, mapped));
                if (mapped.status() == ProgramResult.Status.CANCELLED
                    || Thread.currentThread().isInterrupted()) {
                    break; // 用户取消或执行器置中断：结果保留，本批停止
                }
            } catch (InterruptedException e) {
                // 当前任务记取消；恢复中断位并停止本批，其余到期任务留在 pending。
                Thread.currentThread().interrupt();
                runs.add(new ProgramRun(task, ProgramResult.cancelled("interrupted")));
                break;
            } catch (Throwable t) {
                // 单任务异常（含 Error）只影响自己，后续任务继续执行。
                runs.add(new ProgramRun(task, ProgramResult.failed(messageOf(t))));
            }
        }
        return runs;
    }

    private static String messageOf(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }

    /** 任务键：会话 + 任务 id，跨会话可复用 taskId。 */
    private record Key(String sessionId, String taskId) {
    }

    /** 任务条目：身份即实例，替换任务会放入新条目，旧条目的移除不会误删新任务。 */
    private static final class Entry {
        private final Key key;
        private final ProgramTask task;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private Entry(ProgramTask task) {
            this.key = new Key(task.sessionId(), task.taskId());
            this.task = task;
        }

        private Key key() {
            return key;
        }

        private ProgramTask task() {
            return task;
        }

        /** @return true 仅对第一个调用者成立 */
        private boolean claim() {
            return claimed.compareAndSet(false, true);
        }
    }
}
