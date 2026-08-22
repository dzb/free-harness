package com.jujin.agent.data.client;

/**
 * 同花顺金融数据服务 (hithink-finance) 全局限流器。
 *
 * <p>实测免费/默认配额对短时突发敏感（连发 ~7 请求即触发 429），
 * 因此默认间隔 2000ms + 抖动 300ms，比腾讯/东财更保守；
 * 可经 config.json 的 {@code ratelimit.hithinkMinIntervalMs} /
 * {@code ratelimit.hithinkMaxJitterMs} 覆盖。
 *
 * <p>静态单例，跨诊断适配器/回填/服务共享同一限流桶；
 * 启动时由 {@code RateLimitApplier} 按配置覆盖默认参数。
 */
public final class HiThinkRateLimiter extends IntervalRateLimiter {

    public static final HiThinkRateLimiter INSTANCE = new HiThinkRateLimiter();

    private HiThinkRateLimiter() {
        super("hithink", 2000, 300);
    }
}
