package com.jujin.harness.data.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 通用区间限流器基类 — 最小请求间隔 + 随机抖动，全局串行。
 *
 * <p>子类以静态单例 {@code INSTANCE} 暴露，保证跨组件（诊断适配器、全市场回填、
 * QuoteService 等）共享同一限流桶。启动时由 {@code RateLimitApplier} 按
 * config.json 的 {@code ratelimit.*} 覆盖默认参数。
 */
public abstract class IntervalRateLimiter {

    private static final Logger LOG = LoggerFactory.getLogger(IntervalRateLimiter.class);

    private final String name;
    private volatile long minIntervalMs;
    private volatile long maxJitterMs;

    private long lastRequestTime;
    private int requestCount;

    protected IntervalRateLimiter(String name, long defaultMinIntervalMs, long defaultMaxJitterMs) {
        this.name = name;
        this.minIntervalMs = defaultMinIntervalMs;
        this.maxJitterMs = defaultMaxJitterMs;
    }

    /** 启动时按配置覆盖限流参数。 */
    public synchronized void configure(long minIntervalMs, long maxJitterMs) {
        this.minIntervalMs = Math.max(0, minIntervalMs);
        this.maxJitterMs = Math.max(0, maxJitterMs);
        LOG.info("{} configured: {}ms + jitter {}ms", name, this.minIntervalMs, this.maxJitterMs);
    }

    /** 当前最小间隔（子类自适应调速读取）。 */
    protected long minIntervalMs() { return minIntervalMs; }

    /** 当前抖动上限（子类自适应调速读取）。 */
    protected long maxJitterMs() { return maxJitterMs; }

    /**
     * 获取发送许可。阻塞直到满足最小间隔 + 随机抖动。
     * 调用后即可发起请求。
     */
    public synchronized void acquire() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastRequestTime;
        long minWait = minIntervalMs + (long) (Math.random() * maxJitterMs);
        if (elapsed < minWait) {
            try {
                Thread.sleep(minWait - elapsed);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        lastRequestTime = System.currentTimeMillis();
        requestCount++;
        if (requestCount % 100 == 0) {
            LOG.info("{}: {} requests sent", name, requestCount);
        }
    }

    public synchronized int requestCount() { return requestCount; }
}