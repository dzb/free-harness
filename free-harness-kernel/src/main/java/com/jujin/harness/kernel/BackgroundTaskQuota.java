package com.jujin.harness.kernel;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 后台任务配额（上层可观测/限流门）：按 kind 的单飞 + 最小提交间隔。
 *
 * <p>不替代底层互斥（BacktestGuard / DataBackfillService.running）：这里只做
 * 提交节奏与可观测拒绝。配置走系统属性：
 * {@code background.<kind>.concurrency}（默认 1）与
 * {@code background.<kind>.minIntervalMs}（默认 5000）。
 */
public final class BackgroundTaskQuota {

    /** 租约：成功时持有单飞许可；close 幂等并释放 active。 */
    public static final class Lease {
        private final BackgroundTaskQuota owner;
        private final boolean acquired;
        private final String reason;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Lease(BackgroundTaskQuota owner, boolean acquired, String reason) {
            this.owner = owner;
            this.acquired = acquired;
            this.reason = reason == null ? "" : reason;
        }

        public boolean acquired() { return acquired; }

        /** busy（并发已满）/ too_fast（提交过快）；成功为空串。 */
        public String reason() { return reason; }

        public void close() {
            if (!acquired || owner == null) return;
            if (!closed.compareAndSet(false, true)) return;
            owner.semaphore.release();
            BackgroundTaskMetrics.activeDec(owner.kind);
        }
    }

    private final String kind;
    private final int concurrency;
    private final long minIntervalMs;
    private final Semaphore semaphore;
    private final AtomicLong lastSubmitAt = new AtomicLong(Long.MIN_VALUE);

    public BackgroundTaskQuota(String kind) {
        this(kind, intProp("background." + kind + ".concurrency", 1),
            longProp("background." + kind + ".minIntervalMs", 5_000L));
    }

    public BackgroundTaskQuota(String kind, int concurrency, long minIntervalMs) {
        this.kind = kind;
        this.concurrency = Math.max(1, concurrency);
        this.minIntervalMs = Math.max(0L, minIntervalMs);
        this.semaphore = new Semaphore(this.concurrency, true);
    }

    /** 工厂：读系统属性（进程内每个服务各持一份）。 */
    public static BackgroundTaskQuota forKind(String kind) {
        return new BackgroundTaskQuota(kind);
    }

    /**
     * 尝试获取配额。失败返回未持有许可的 Lease（拒绝已计入 metrics）。
     *
     * <p>拒绝原因：{@code busy}（当前并发已满）或 {@code too_fast}（距上次提交过近）。
     */
    public synchronized Lease tryAcquire() {
        long now = System.currentTimeMillis();
        long last = lastSubmitAt.get();
        if (minIntervalMs > 0 && last != Long.MIN_VALUE && now - last < minIntervalMs) {
            BackgroundTaskMetrics.rejected(kind);
            return new Lease(null, false, "too_fast");
        }
        if (!semaphore.tryAcquire()) {
            BackgroundTaskMetrics.rejected(kind);
            return new Lease(null, false, "busy");
        }
        lastSubmitAt.set(now);
        BackgroundTaskMetrics.submitted(kind);
        BackgroundTaskMetrics.activeInc(kind);
        return new Lease(this, true, "");
    }

    public String kind() { return kind; }
    public int concurrency() { return concurrency; }
    public long minIntervalMs() { return minIntervalMs; }
    public int availablePermits() { return semaphore.availablePermits(); }

    /** 测试/运维：清空提交间隔（不释放在途许可）。 */
    public void resetInterval() { lastSubmitAt.set(Long.MIN_VALUE); }

    private static int intProp(String key, int def) {
        try {
            return Integer.parseInt(System.getProperty(key, String.valueOf(def)));
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static long longProp(String key, long def) {
        try {
            return Long.parseLong(System.getProperty(key, String.valueOf(def)));
        } catch (RuntimeException e) {
            return def;
        }
    }
}
