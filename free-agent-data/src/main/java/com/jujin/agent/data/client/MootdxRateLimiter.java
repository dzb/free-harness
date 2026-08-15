package com.jujin.agent.data.client;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.agent.data.service.QuoteService;
import com.jujin.agent.data.client.MootdxClient;

/**
 * Mootdx (TDX 协议) 统一限流器 — 防封。
 *
 * <p>所有 MootdxClient 的 TCP 连接/取数前调用 {@link #acquire()}。
 * TDX 公共服务器对连接频率敏感：过快/过密的连续 TCP 连接易被临时封 IP。
 * 全局单例保证跨组件（诊断适配器、全市场回填、QuoteService）共享限流桶。
 *
 * <p>阈值来自社区实测：串行、≥500ms 间隔 + 随机抖动，单服务器 5 分钟缓存期内
 * 持续 ≤2 req/s 视为安全。批量场景（全市场回填）天然被串行化。
 */
public final class MootdxRateLimiter {

    private static final Logger LOG = LoggerFactory.getLogger(MootdxRateLimiter.class);

    /** 默认最小请求间隔（毫秒）。默认 500ms + 0~200ms 随机抖动 = 500~700ms。 */
    private static final long DEFAULT_MIN_INTERVAL_MS = 500;
    private static final long DEFAULT_MAX_JITTER_MS = 200;

    private volatile long minIntervalMs = DEFAULT_MIN_INTERVAL_MS;
    private volatile long maxJitterMs = DEFAULT_MAX_JITTER_MS;

    private long lastRequestTime;
    private int requestCount;

    /** 全局单例。 */
    public static final MootdxRateLimiter INSTANCE = new MootdxRateLimiter();

    private MootdxRateLimiter() {}

    /**
     * 启动时按配置覆盖限流参数（来自 config.json 的 {@code ratelimit.mootdxMinIntervalMs} 等）。
     */
    public void configure(long minIntervalMs, long maxJitterMs) {
        this.minIntervalMs = Math.max(0, minIntervalMs);
        this.maxJitterMs = Math.max(0, maxJitterMs);
        LOG.info("MootdxRateLimiter configured: {}ms + jitter {}ms", this.minIntervalMs, this.maxJitterMs);
    }

    /**
     * 获取发送许可。阻塞直到满足最小间隔。
     * 调用后即可发起 mootdx TCP 连接/取数请求。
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
            LOG.info("MootdxRateLimiter: {} requests sent", requestCount);
        }
    }

    public int requestCount() { return requestCount; }
}
