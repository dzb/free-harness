package com.jujin.harness.app.chat;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 会话运行准入 — 每个 chat 会话同一时刻只允许一条运行流。
 *
 * <p>吸收自 solon-ai {@code AdmissionGate} 的核心语义，但按 free-harness 的同步 HTTP
 * 形态简化：
 * <ul>
 *   <li>「判定 + 占位」在同一把 {@link ConcurrentHashMap#putIfAbsent} 内完成，
 *       不存在先判空闲、再被另一请求抢先的窗口；</li>
 *   <li>占位即运行：拿到 {@link ActiveRun} 的线程执行 chat，结束时 {@code close()}；</li>
 *   <li>占位带陈旧上限（{@value #STALE_MS}ms），异常退出留下的孤儿不会永久堵住会话；</li>
 *   <li>{@code cancel()} 置位并中断执行线程，{@code AgentRunner} 在轮次/工具边界检查，
 *       阻塞在 LLM/工具上的线程通过 interrupt 退出。</li>
 * </ul>
 *
 * <p>只做 chat 会话的互斥与运行中插话（steer）邮箱；不承担排队/多租户。
 */
public final class ChatSessionRuns {

    private static final Logger LOG = LoggerFactory.getLogger(ChatSessionRuns.class);

    /** 运行占位的陈旧上限：超过视为泄漏（正常 chat 墙钟预算 15 分钟）。 */
    static final long STALE_MS = 30 * 60_000L;

    /** 单次运行的插话邮箱上限（与 solon-ai steer 同样故意很小，防止上下文膨胀）。 */
    static final int MAX_STEERS = 5;
    /** 单条插话字符上限。 */
    static final int MAX_STEER_CHARS = 2_000;

    private final ConcurrentHashMap<String, ActiveRun> active = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    /**
     * 尝试占住会话。
     *
     * @return null = 已有运行（含刚被取消但尚未释放的）；非 null = 已占住，调用方必须 close
     */
    public ActiveRun tryAcquire(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        synchronized (active) {
            active(sessionId);   // 清理陈旧占位
            var run = new ActiveRun(sessionId, "run-" + seq.incrementAndGet());
            var prev = active.putIfAbsent(sessionId, run);
            return prev == null ? run : null;
        }
    }

    /** D7：同一临界区内判定空闲并执行（恢复 journal 与新 run 占位互斥）。 */
    public boolean ifIdle(String sessionId, Runnable action) {
        if (sessionId == null || sessionId.isBlank() || action == null) return false;
        synchronized (active) {
            if (active(sessionId) != null) return false;
            action.run();
            return true;
        }
    }

    /** 当前活跃运行；陈旧（异常退出未释放）占位在这里清理。 */
    public ActiveRun active(String sessionId) {
        if (sessionId == null) return null;
        var run = active.get(sessionId);
        if (run != null && run.stale()) {
            if (active.remove(sessionId, run)) {
                LOG.warn("清理陈旧会话运行占位: session={} run={} startedAt={}",
                    sessionId, run.runId(), run.startedAt());
            }
            return null;
        }
        return run;
    }

    public boolean busy(String sessionId) {
        return active(sessionId) != null;
    }

    /** 请求停止；返回 false 表示当前没有运行（或已请求过停止）。 */
    public boolean cancel(String sessionId) {
        var run = active(sessionId);
        return run != null && run.cancel();
    }

    public Status status(String sessionId) {
        var run = active(sessionId);
        if (run == null) return Status.IDLE;
        return new Status(true, run.runId(), run.startedAt(), run.cancelled(),
            run.pendingSteers());
    }

    /** 运行态只读快照（pending HITL 由 ChatAgent 组合进来）。 */
    public record Status(boolean busy, String activeRunId, long startedAt, boolean cancelRequested,
                         int pendingSteers) {
        static final Status IDLE = new Status(false, null, 0L, false, 0);
    }

    /** 一次已占住的运行。 */
    public final class ActiveRun implements AutoCloseable {
        private final String sessionId;
        private final String runId;
        private final long startedAt = System.currentTimeMillis();
        private final AtomicBoolean cancelRequested = new AtomicBoolean();
        private final ConcurrentLinkedQueue<String> steers = new ConcurrentLinkedQueue<>();
        private volatile Thread thread;
        /** 只有 AgentRunner 工具循环路径可插话；诊断/批量路径不消费邮箱。 */
        private volatile boolean steerable;
        /** 最近一次历史追加是否真正落盘；决定 journal 收尾还是保留可恢复态。 */
        private volatile boolean lastAppendPersisted = true;
        private volatile boolean suspended;

        private ActiveRun(String sessionId, String runId) {
            this.sessionId = sessionId;
            this.runId = runId;
        }

        public String sessionId() { return sessionId; }
        public String runId() { return runId; }
        public long startedAt() { return startedAt; }
        public boolean cancelled() { return cancelRequested.get(); }
        public boolean steerable() { return steerable; }
        public boolean lastAppendPersisted() { return lastAppendPersisted; }
        public void setLastAppendPersisted(boolean persisted) { lastAppendPersisted = persisted; }
        public boolean suspended() { return suspended; }
        public void markSuspended() { suspended = true; }
        /** 进入可插话路径（AgentRunner 工具循环）时置位；一旦置位在本 run 内保持。 */
        public void markSteerable() { steerable = true; }

        /** 绑定执行线程；若停止请求先到，绑定后立即中断。 */
        public void bind(Thread thread) {
            this.thread = thread;
            if (thread != null && cancelRequested.get()) thread.interrupt();
        }

        /** 置位停止、清空插话并中断执行线程；幂等（重复调用返回 false）。 */
        public boolean cancel() {
            if (!cancelRequested.compareAndSet(false, true)) return false;
            steers.clear();
            var t = thread;
            if (t != null) t.interrupt();
            return true;
        }

        /**
         * 运行中插话：入队，等下一个推理边界由 AgentRunner 注入。
         *
         * @return false = run 已停止 / 文本为空 / 邮箱已满
         */
        public boolean steer(String text) {
            if (!steerable || cancelRequested.get() || text == null || text.isBlank()) return false;
            String clean = text.strip();
            if (clean.length() > MAX_STEER_CHARS) return false;
            if (steers.size() >= MAX_STEERS) return false;
            return steers.offer(clean);
        }

        /** 取走当前邮箱（旧→新）；AgentRunner 在每轮开始时调用。 */
        public java.util.List<String> drainSteers() {
            var out = new java.util.ArrayList<String>();
            String s;
            while ((s = steers.poll()) != null) out.add(s);
            return out;
        }

        public int pendingSteers() {
            return steers.size();
        }

        boolean stale() {
            return System.currentTimeMillis() - startedAt > STALE_MS;
        }

        /** 释放占位；只清自己（迟到的旧 run 不会误清新 run）。 */
        @Override
        public void close() {
            steers.clear();
            active.remove(sessionId, this);
        }
    }
}
