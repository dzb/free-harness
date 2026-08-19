package com.jujin.agent.data.client;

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
public final class MootdxRateLimiter extends IntervalRateLimiter {

    /** 默认最小请求间隔（毫秒）。默认 500ms + 0~200ms 随机抖动 = 500~700ms。 */
    private static final long DEFAULT_MIN_INTERVAL_MS = 500;
    private static final long DEFAULT_MAX_JITTER_MS = 200;

    /** 全局单例。 */
    public static final MootdxRateLimiter INSTANCE = new MootdxRateLimiter();

    private MootdxRateLimiter() {
        super("MootdxRateLimiter", DEFAULT_MIN_INTERVAL_MS, DEFAULT_MAX_JITTER_MS);
    }
}