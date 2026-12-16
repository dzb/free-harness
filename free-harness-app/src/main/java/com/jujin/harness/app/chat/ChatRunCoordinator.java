package com.jujin.harness.app.chat;

import java.util.List;

/**
 * 会话运行控制：准入（单飞）、停止、运行中插话、运行中排队。
 *
 * <p>Phase 4 第一刀：从 {@link ChatAgent} 抽出的独立对象，持有
 * {@link ChatSessionRuns}、{@link ChatQueue} 与当前线程的 {@code ActiveRun}
 * ThreadLocal。HITL 审批、journal、SSE 投递仍留在 ChatAgent，不在本类职责内。
 *
 * <p>行为与抽取前完全一致：错误 reason 文案、队列状态名、上限与分支都不变。
 */
public final class ChatRunCoordinator {

    /** 单条排队消息字符上限（与 HTTP 层校验一致）。 */
    static final int MAX_QUEUE_CHARS = 2_000;

    /** 一条排队消息（对外形状，不暴露内部 queue 条目）。 */
    public record QueuedMessage(String queueId, String sessionId, String userId, String accountId,
                                String message, List<String> attachmentIds, long createdAt) {}

    /** 排队受理结果；reason 为 null 表示已入队。 */
    public record QueueResult(boolean queued, String reason, String queueId) {}

    /** 排队状态（对外只暴露小写状态名，不暴露内部枚举）。 */
    public record QueueStatus(String queueId, String state, String preview, long createdAt,
                              String error) {}

    /** 插话结果；reason 为 null 表示已入队。 */
    public record SteerResult(boolean steered, String reason, int queuedSteers) {}

    private final ChatSessionRuns runs = new ChatSessionRuns();
    private final ChatQueue queue = new ChatQueue();
    /** 当前线程占住的运行（供 ChatAgent/AgentRunner 在本次 run 内读取）。 */
    private final ThreadLocal<ChatSessionRuns.ActiveRun> current = new ThreadLocal<>();

    /** 尝试占住会话；null = 忙。调用方必须 close。 */
    public ChatSessionRuns.ActiveRun tryAcquire(String sessionId) {
        return runs.tryAcquire(sessionId);
    }

    /** 当前活跃运行（含陈旧占位清理）。 */
    public ChatSessionRuns.ActiveRun active(String sessionId) {
        return runs.active(sessionId);
    }

    /** D7：会话空闲时在同一临界区执行动作（与 tryAcquire 互斥）。 */
    public boolean ifIdle(String sessionId, Runnable action) {
        return runs.ifIdle(sessionId, action);
    }

    /** 当前线程占住的运行。 */
    public ChatSessionRuns.ActiveRun current() {
        return current.get();
    }

    /** 绑定当前线程的运行。 */
    public void setCurrent(ChatSessionRuns.ActiveRun run) {
        current.set(run);
    }

    public void clearCurrent() {
        current.remove();
    }

    /** 运行态快照（pending HITL 由 ChatAgent 组合进来）。 */
    public ChatSessionRuns.Status status(String sessionId) {
        return runs.status(sessionId);
    }

    /** 停止当前会话的 chat 运行与排队；返回 false = 两者都不存在。 */
    public boolean stop(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        boolean queued = cancelQueued(sessionId);
        boolean running = runs.cancel(sessionId);
        return running || queued;
    }

    /**
     * 运行中插话：写进当前 run 的邮箱，下一个推理边界生效。
     * reason 文案与原 ChatAgent 实现保持一致。
     */
    public SteerResult steer(String sessionId, String text) {
        if (sessionId == null || sessionId.isBlank()) {
            return new SteerResult(false, "missing_session", 0);
        }
        if (text == null || text.isBlank()) {
            return new SteerResult(false, "empty_message", 0);
        }
        String clean = text.strip();
        if (clean.length() > ChatSessionRuns.MAX_STEER_CHARS) {
            return new SteerResult(false, "message_too_long", 0);
        }
        var run = runs.active(sessionId);
        if (run == null || run.cancelled()) {
            return new SteerResult(false, "no_active_run", 0);
        }
        if (!run.steerable()) {
            return new SteerResult(false, "not_steerable", 0);
        }
        boolean accepted = run.steer(clean);
        return accepted
            ? new SteerResult(true, null, run.pendingSteers())
            : new SteerResult(false, run.pendingSteers() >= ChatSessionRuns.MAX_STEERS
                ? "steer_queue_full" : "steer_rejected", run.pendingSteers());
    }

    /** 取走当前线程运行邮箱里的插话（AgentRunner 每轮开始时调用）。 */
    public List<String> drainSteers() {
        var run = current.get();
        return run == null ? List.of() : run.drainSteers();
    }

    /** 便捷入口：由原始参数构造候选消息。 */
    public QueueResult enqueue(String userId, String message, String sessionId,
                               List<String> attachmentIds, String accountId) {
        return enqueue(new QueuedMessage(null, sessionId, userId, accountId, message,
            attachmentIds, 0L));
    }

    /**
     * 运行中排队：受理一条消息，当前 run 结束后自动执行。
     * 校验空/超长/无活跃 run；userId/account 缺省补 default。
     */
    public QueueResult enqueue(QueuedMessage candidate) {
        if (candidate == null || candidate.message() == null || candidate.message().isBlank()) {
            return new QueueResult(false, "empty_message", null);
        }
        String clean = candidate.message().strip();
        if (clean.length() > MAX_QUEUE_CHARS) {
            return new QueueResult(false, "message_too_long", null);
        }
        String sessionId = candidate.sessionId();
        if (sessionId == null || sessionId.isBlank()) {
            return new QueueResult(false, "no_active_run", null);
        }
        var active = runs.active(sessionId);
        if (active == null || active.cancelled()) {
            return new QueueResult(false, "no_active_run", null);
        }
        String queueId = queue.newId();
        String userId = candidate.userId() == null || candidate.userId().isBlank()
            ? ChatAgent.DEFAULT_USER_ID : candidate.userId();
        String accountId = candidate.accountId() == null || candidate.accountId().isBlank()
            ? ChatSessionStore.DEFAULT_ACCOUNT : candidate.accountId();
        var item = new ChatQueue.Item(queueId, sessionId, userId, accountId, clean,
            candidate.attachmentIds() == null ? List.of()
                : List.copyOf(candidate.attachmentIds()),
            System.currentTimeMillis());
        return queue.offer(item)
            ? new QueueResult(true, null, queueId)
            : new QueueResult(false, "queue_full", null);
    }

    /** 当前会话排队状态；无队列返回 null。 */
    public QueueStatus queueStatus(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        var s = queue.status(sessionId);
        return s == null ? null : new QueueStatus(s.queueId(), s.state().name().toLowerCase(),
            s.preview(), s.createdAt(), s.error());
    }

    public String newQueueId() {
        return queue.newId();
    }

    /** 取走队首排队消息并置 RUNNING；没有返回 null。 */
    public QueuedMessage claimQueued(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        var item = queue.claim(sessionId);
        return item == null ? null : toMessage(item);
    }

    /** 队列消息是否已取消（执行循环每轮重试前检查）。 */
    public boolean queueCancelled(String queueId) {
        return queueId == null || queue.cancelled(queueId);
    }

    public void completeQueued(String queueId) {
        queue.complete(queueId);
    }

    public void failQueued(String queueId, String error) {
        queue.fail(queueId, error);
    }

    /** 取消会话排队（不影响当前 run）。 */
    public boolean cancelQueued(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        var before = queue.status(sessionId);
        if (before == null || (before.state() != ChatQueue.State.QUEUED
                && before.state() != ChatQueue.State.RUNNING)) {
            return false;
        }
        queue.cancel(sessionId);
        return true;
    }

    /** 清理已结束的队列状态；RUNNING 分支同时取消当前 run。 */
    public boolean clearQueue(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        var snapshot = queue.status(sessionId);
        if (snapshot == null) return false;
        if (snapshot.state() == ChatQueue.State.RUNNING) {
            queue.cancel(sessionId);
            runs.cancel(sessionId);   // 已真正开始执行：停止运行，而不只是改状态
            return true;
        }
        if (snapshot.state() == ChatQueue.State.QUEUED) {
            queue.cancel(sessionId);
            return true;
        }
        queue.clear(sessionId);
        return true;
    }

    /** 会话删除/清空时无条件丢弃队列（先取消再移除，执行循环会看到 cancelled）。 */
    public void clearSessionQueue(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        queue.cancel(sessionId);
        queue.clear(sessionId);
    }

    private static QueuedMessage toMessage(ChatQueue.Item item) {
        return new QueuedMessage(item.queueId(), item.sessionId(), item.userId(),
            item.accountId(), item.message(), item.attachmentIds(), item.createdAt());
    }
}
