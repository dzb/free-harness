package com.jujin.harness.app.chat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 会话级排队 — 当前 run 结束后自动执行下一条用户消息。
 *
 * <p>与运行准入（{@link ChatSessionRuns}）分工：
 * <ul>
 *   <li>准入层保证同一会话只有一条 run；</li>
 *   <li>队列层只保存「等这条 run 结束再做」的用户消息，由当前 run 的
 *       {@code finally} 触发执行；</li>
 *   <li>单会话只允许一条待执行消息（{@code QUEUED} 或 {@code RUNNING}），
 *       避免多客户端把会话变成一个无界工作队列。</li>
 * </ul>
 *
 * <p>队列在内存中，不跨重启；服务重启后未执行的排队消息丢失。结果写入会话历史，
 * 客户端通过 {@code GET /api/chat/queue} 轮询状态后刷新历史。
 */
final class ChatQueue {

    /** 单会话允许的排队状态。 */
    enum State { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    /** 一条已受理的排队消息。 */
    record Item(String queueId, String sessionId, String userId, String accountId,
                String message, java.util.List<String> attachmentIds, long createdAt) {}

    /** 对外状态快照（不含完整消息，只给预览）。 */
    record Snapshot(String queueId, State state, String preview, long createdAt, String error) {}

    private static final int PREVIEW_CHARS = 80;

    private static final class Entry {
        final Item item;
        volatile State state = State.QUEUED;
        volatile String error;

        Entry(Item item) { this.item = item; }
    }

    private final Map<String, Entry> bySession = new ConcurrentHashMap<>();
    private final Map<String, Entry> byId = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    /** 新队列 id（前缀 q-，避免与会话 sid 混淆）。 */
    String newId() {
        return "q-" + seq.incrementAndGet();
    }

    /**
     * 受理排队；同会话已有 QUEUED/RUNNING 时拒绝（返回 false）。
     * DONE/FAILED/CANCELLED 的旧条目可被新消息覆盖。
     */
    synchronized boolean offer(Item item) {
        if (item == null || item.queueId() == null || item.sessionId() == null) return false;
        var prev = bySession.get(item.sessionId());
        if (prev != null && (prev.state == State.QUEUED || prev.state == State.RUNNING)) {
            return false;
        }
        if (prev != null) byId.remove(prev.item.queueId());
        var entry = new Entry(item);
        bySession.put(item.sessionId(), entry);
        byId.put(item.queueId(), entry);
        return true;
    }

    /** 取走队首并置 RUNNING；没有 QUEUED 时返回 null。 */
    synchronized Item claim(String sessionId) {
        var entry = bySession.get(sessionId);
        if (entry == null || entry.state != State.QUEUED) return null;
        entry.state = State.RUNNING;
        return entry.item;
    }

    /** 标记完成；只对 RUNNING 生效（取消/失败不复活）。 */
    synchronized void complete(String queueId) {
        var entry = byId.get(queueId);
        if (entry != null && entry.state == State.RUNNING) entry.state = State.DONE;
    }

    /** 标记失败；只对 RUNNING 生效。 */
    synchronized void fail(String queueId, String error) {
        var entry = byId.get(queueId);
        if (entry != null && entry.state == State.RUNNING) {
            entry.error = error;
            entry.state = State.FAILED;
        }
    }

    /** 取消会话的待执行/执行中消息；不删除条目（客户端还能看到 CANCELLED）。 */
    synchronized void cancel(String sessionId) {
        var entry = bySession.get(sessionId);
        if (entry != null && (entry.state == State.QUEUED || entry.state == State.RUNNING)) {
            entry.state = State.CANCELLED;
        }
    }

    /** 队列消息是否已取消（执行循环在每轮重试前检查）。 */
    boolean cancelled(String queueId) {
        var entry = byId.get(queueId);
        return entry == null || entry.state == State.CANCELLED;
    }

    /** 状态快照；无队列返回 null。 */
    Snapshot status(String sessionId) {
        var entry = bySession.get(sessionId);
        if (entry == null) return null;
        String msg = entry.item.message() == null ? "" : entry.item.message().strip();
        String preview = msg.length() > PREVIEW_CHARS
            ? msg.substring(0, PREVIEW_CHARS) + "…" : msg;
        return new Snapshot(entry.item.queueId(), entry.state, preview,
            entry.item.createdAt(), entry.error);
    }

    /** 清除会话队列；调用方应先 cancel，执行循环随后会看到 cancelled。 */
    synchronized void clear(String sessionId) {
        var entry = bySession.remove(sessionId);
        if (entry != null) byId.remove(entry.item.queueId());
    }
}
