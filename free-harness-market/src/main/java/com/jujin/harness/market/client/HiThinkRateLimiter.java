package com.jujin.harness.market.client;

/**
 * 同花顺金融数据服务 (hithink-finance) 全局限流器。
 *
 * <p>默认间隔 2000ms + 抖动 300ms（官方"约定 QPS"未披露，实测对突发敏感）；
 * 可经 config.json 的 {@code ratelimit.hithinkMinIntervalMs} /
 * {@code ratelimit.hithinkMaxJitterMs} 覆盖。
 *
 * <p><b>自适应调速</b>：收到服务端 429 时 {@link #onRateLimited()} 把间隔翻倍
 * （上限 15s）以适配当前账号的实际配额；连续 5 分钟无 429 后
 * {@link #onSuccess()} 恢复默认间隔。未知配额场景下自动收敛到安全速率。
 *
 * <p>静态单例，跨诊断适配器/回填/服务共享同一限流桶。
 */
public final class HiThinkRateLimiter extends IntervalRateLimiter {

    public static final HiThinkRateLimiter INSTANCE = new HiThinkRateLimiter();

    private static final long DEFAULT_INTERVAL_MS = 2000;
    private static final long DEFAULT_JITTER_MS = 300;
    /** 自适应上限 — 429 时最多翻倍到 15s/请求。 */
    private static final long MAX_INTERVAL_MS = 15_000;
    /** 持续无 429 多久后恢复默认间隔。 */
    private static final long RECOVER_AFTER_MS = 5 * 60_000L;

    private volatile long lastRateLimitedAt = 0;
    /** 恢复基准 = 外部配置值（审计修复：旧实现恢复回编译默认，静默覆盖 config.json 的 ratelimit.*）。 */
    private volatile long baselineIntervalMs = DEFAULT_INTERVAL_MS;
    private volatile long baselineJitterMs = DEFAULT_JITTER_MS;

    private HiThinkRateLimiter() {
        super("hithink", DEFAULT_INTERVAL_MS, DEFAULT_JITTER_MS);
    }

    /** 外部/启动配置入口（RateLimitApplier）— 同时更新自适应恢复基准。 */
    @Override
    public void configure(long minIntervalMs, long maxJitterMs) {
        baselineIntervalMs = minIntervalMs;
        baselineJitterMs = maxJitterMs;
        super.configure(minIntervalMs, maxJitterMs);
    }

    /** 服务端 429 信号 — 间隔翻倍（上限 {@link #MAX_INTERVAL_MS}），不污染恢复基准。 */
    public synchronized void onRateLimited() {
        lastRateLimitedAt = System.currentTimeMillis();
        long next = Math.min(minIntervalMs() * 2, MAX_INTERVAL_MS);
        if (next != minIntervalMs()) {
            super.configure(next, maxJitterMs());
        }
    }

    /** 成功响应信号 — 长时间无 429 后恢复配置基准间隔。 */
    public void onSuccess() {
        if (lastRateLimitedAt == 0) return;
        if (System.currentTimeMillis() - lastRateLimitedAt <= RECOVER_AFTER_MS) return;
        synchronized (this) {
            if (System.currentTimeMillis() - lastRateLimitedAt <= RECOVER_AFTER_MS) return;
            super.configure(baselineIntervalMs, baselineJitterMs);
            lastRateLimitedAt = 0;
        }
    }
}
