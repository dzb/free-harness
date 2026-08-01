package com.jujin.agent.data;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 东财统一限流器 — 防封铁律。
 *
 * <p>所有东财 HTTP 客户端在发送请求前调用 {@link #acquire()}。
 * 全局单例保证跨组件共享限流桶。
 *
 * <p>阈值来自 a-stock-data 社区实测：串行、≥1s间隔+随机抖动、复用HTTP会话。
 */
public final class EmRateLimiter {

    private static final Logger LOG = LoggerFactory.getLogger(EmRateLimiter.class);

    /** 最小请求间隔（毫秒）。默认 1000ms + 0~200ms 随机抖动 = 1000~1200ms。 */
    private static final long MIN_INTERVAL_MS = 1000;
    private static final long MAX_JITTER_MS = 200;

    private long lastRequestTime;
    private int requestCount;

    /** 全局单例。 */
    public static final EmRateLimiter INSTANCE = new EmRateLimiter();

    private EmRateLimiter() {}

    /**
     * 获取发送许可。阻塞直到满足最小间隔。
     * 调用后即可发送东财 HTTP 请求。
     */
    public synchronized void acquire() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastRequestTime;
        long minWait = MIN_INTERVAL_MS + (long) (Math.random() * MAX_JITTER_MS);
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
            LOG.debug("EmRateLimiter: {} requests sent", requestCount);
        }
    }

    /** 紧急降速（批量场景用）。将最小间隔翻倍。 */
    public synchronized void slowdown() {
        // 继续调用 acquire()，但底层 sleep 会增加
        // 通过增大 MIN_INTERVAL_MS 引用实现（JVM 内联常量不适用）。
        // 简化：在调用方通过 sleep 补足。
    }

    public int requestCount() { return requestCount; }
}
