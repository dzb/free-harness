package com.jujin.harness.diagnosis;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单次 DAG run 的墙钟闸门：让已经发出的 LLM 请求也服从整跑预算。
 *
 * <p>审计发现 {@code DiagnosisGraph.evalWithBudget} 超时后只做
 * {@code Future.cancel(true)}。JDK HttpClient 的阻塞 {@code send()} 不保证被中断，
 * 旧 run 在超时后仍会继续重试（真实日志里 25 分钟超时后又跑了 5 分钟）。
 * {@code HttpLlmClient} 在每次发送前按本闸门剩余预算收缩 request timeout，并在
 * 重试循环里检查 cancelled/deadline，超时后不再发起下一次请求。
 *
 * <p>key 为 {@link com.jujin.harness.market.DiagnosticContext#getDiagnosisId()}；
 * 该值经 MDC 快照传播到 DAG 各分支线程。非诊断的 LLM 调用没有 arm → 不影响。
 */
final class DiagnosisRunGuard {

    private static final class State {
        final long deadlineNanos;
        final AtomicBoolean cancelled = new AtomicBoolean();

        State(long deadlineNanos) { this.deadlineNanos = deadlineNanos; }
    }

    private static final ConcurrentHashMap<String, State> RUNS = new ConcurrentHashMap<>();

    private DiagnosisRunGuard() {}

    /** 为本次 run 装预算。budgetMillis <= 0 或 diagId 空 = 不启用（保留原行为）。 */
    static void arm(String diagId, long budgetMillis) {
        if (diagId == null || diagId.isBlank() || budgetMillis <= 0) return;
        RUNS.put(diagId, new State(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)));
    }

    /** 超时/取消时调用；后续 HTTP 发送与重试立即退出。 */
    static void cancel(String diagId) {
        if (diagId == null) return;
        State s = RUNS.get(diagId);
        if (s != null) s.cancelled.set(true);
    }

    /** 是否已取消或已超过墙钟预算。未 arm 的 diagId 恒 false（非 DAG 调用不受影响）。 */
    static boolean aborted(String diagId) {
        if (diagId == null) return false;
        State s = RUNS.get(diagId);
        if (s == null) return false;
        return s.cancelled.get() || s.deadlineNanos - System.nanoTime() <= 0;
    }

    /**
     * 距离预算到期的毫秒数；未 arm（非诊断）返回 {@link Long#MAX_VALUE} 表示不限制。
     * 已到期返回 0。
     */
    static long remainingMillis(String diagId) {
        if (diagId == null) return Long.MAX_VALUE;
        State s = RUNS.get(diagId);
        if (s == null) return Long.MAX_VALUE;
        if (s.cancelled.get()) return 0;
        long remain = TimeUnit.NANOSECONDS.toMillis(s.deadlineNanos - System.nanoTime());
        return Math.max(0, remain);
    }

    /** eval 线程结束时清理（超时 abandonment 时由 eval 线程自己清，父线程不要提前清）。 */
    static void clear(String diagId) {
        if (diagId != null) RUNS.remove(diagId);
    }
}
