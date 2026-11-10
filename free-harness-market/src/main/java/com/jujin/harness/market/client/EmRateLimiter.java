package com.jujin.harness.market.client;

/**
 * 东财统一限流器 — 防封铁律。
 *
 * <p>所有东财 HTTP 客户端在发送请求前调用 {@link #acquire()}。
 * 全局单例保证跨组件共享限流桶。
 *
 * <p>阈值来自 a-stock-data 社区实测：串行、≥1s间隔+随机抖动、复用HTTP会话。
 */
public final class EmRateLimiter extends IntervalRateLimiter {

    /** 默认最小请求间隔（毫秒）。默认 1000ms + 0~200ms 随机抖动 = 1000~1200ms。 */
    private static final long DEFAULT_MIN_INTERVAL_MS = 1000;
    private static final long DEFAULT_MAX_JITTER_MS = 200;

    /** 全局单例。 */
    public static final EmRateLimiter INSTANCE = new EmRateLimiter();

    private EmRateLimiter() {
        super("EmRateLimiter", DEFAULT_MIN_INTERVAL_MS, DEFAULT_MAX_JITTER_MS);
    }
}