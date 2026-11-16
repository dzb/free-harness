package com.jujin.harness.market.client;

import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 通用区间限流器基类 — 最小请求间隔 + 随机抖动，全局串行。
 *
 * <p>子类以静态单例 {@code INSTANCE} 暴露，保证跨组件（诊断适配器、全市场回填、
 * QuoteService 等）共享同一限流桶。启动时由 {@code RateLimitApplier} 按
 * config.json 的 {@code ratelimit.*} 覆盖默认参数。
 *
 * <p><b>锁域纪律</b>（审计修复 2026-09）：槽位预约在 pacing 锁内只做算术，
 * 睡眠移到锁外 — 旧实现 synchronized 内 sleep，把 {@code configure()}（监控热调参）
 * 与 {@code requestCount()} 一并拖住；间隔计量用 {@code nanoTime}（免疫 NTP 回拨）；
 * 中断不再被吞后照常放行 — 恢复标志并抛 {@link InterruptedException}（unchecked），
 * 使取消/停机 fail-fast，而非继续轰击上游。
 */
public abstract class IntervalRateLimiter {
    // 配速核心与 TencentRateLimiter 同款锁域纪律（后者刻意未继承——叠加退避/冷却/落盘），改动须双改。

    private static final Logger LOG = LoggerFactory.getLogger(IntervalRateLimiter.class);

    /** 停机/取消时 acquire 被中断 — unchecked，由调用方的 per-request catch 消化。 */
    public static final class Interrupted extends RuntimeException {
        Interrupted(String name, InterruptedException cause) {
            super("interrupted while waiting for " + name + " rate limiter", cause);
        }
    }

    private final String name;
    private volatile long minIntervalMs;
    private volatile long maxJitterMs;

    private final Object pacingLock = new Object();
    private long lastSlotNs;                       // guarded by pacingLock（槽位预约）
    private final AtomicInteger requestCount = new AtomicInteger();

    protected IntervalRateLimiter(String name, long defaultMinIntervalMs, long defaultMaxJitterMs) {
        this.name = name;
        this.minIntervalMs = defaultMinIntervalMs;
        this.maxJitterMs = defaultMaxJitterMs;
    }

    /** 启动时按配置覆盖限流参数。锁外可即时生效（pacing 锁不再被睡眠占住）。 */
    public void configure(long minIntervalMs, long maxJitterMs) {
        this.minIntervalMs = Math.max(0, minIntervalMs);
        this.maxJitterMs = Math.max(0, maxJitterMs);
        LOG.info("{} configured: {}ms + jitter {}ms", name, this.minIntervalMs, this.maxJitterMs);
    }

    /** 当前最小间隔（子类自适应调速读取）。 */
    protected long minIntervalMs() { return minIntervalMs; }

    /** 当前抖动上限（子类自适应调速读取）。 */
    protected long maxJitterMs() { return maxJitterMs; }

    /**
     * 获取发送许可。阻塞直到满足最小间隔 + 随机抖动 — 等待全程不持共享锁。
     * 调用后即可发起请求。
     *
     * @throws Interrupted 线程被中断（取消/停机）：中断标志保留，请求不发放行
     */
    public void acquire() {
        long waitNs;
        synchronized (pacingLock) {
            long now = System.nanoTime();
            long minWaitNs = (minIntervalMs + (long) (Math.random() * maxJitterMs)) * 1_000_000L;
            long slot = Math.max(now, lastSlotNs + minWaitNs);
            lastSlotNs = slot;
            waitNs = slot - now;
        }
        if (waitNs > 0) {
            try {
                Thread.sleep(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Interrupted(name, e);
            }
        }
        int count = requestCount.incrementAndGet();
        if (count % 100 == 0) {
            LOG.info("{}: {} requests sent", name, count);
        }
    }

    public int requestCount() { return requestCount.get(); }
}
