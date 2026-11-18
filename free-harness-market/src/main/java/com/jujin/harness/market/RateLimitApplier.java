package com.jujin.harness.market;

import com.jujin.harness.market.client.EmRateLimiter;
import com.jujin.harness.market.client.HiThinkRateLimiter;
import com.jujin.harness.market.client.TencentRateLimiter;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 启动时把 config.json 的 {@code ratelimit.*} 参数应用到全局限流单例。
 *
 * <p>限流器是 data-client 层的静态单例（调用方在静态上下文中使用 INSTANCE），
 * 无法直接 @Symbol 注入；通过 IoC 钩子在容器启动时一次性覆盖默认值。
 * 缺省沿用各限流器内置默认，无需配置也可运行。
 */
public final class RateLimitApplier implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(RateLimitApplier.class);

    private final long emMinIntervalMs;
    private final long emMaxJitterMs;
    private final long tencentMinIntervalMs;
    private final long tencentMaxJitterMs;
    private final long hithinkMinIntervalMs;
    private final long hithinkMaxJitterMs;

    @Inject
    public RateLimitApplier(
            @Symbol("${ratelimit.emMinIntervalMs:1000}") long emMinIntervalMs,
            @Symbol("${ratelimit.emMaxJitterMs:200}") long emMaxJitterMs,
            @Symbol("${ratelimit.tencentMinIntervalMs:500}") long tencentMinIntervalMs,
            @Symbol("${ratelimit.tencentMaxJitterMs:100}") long tencentMaxJitterMs,
            @Symbol("${ratelimit.hithinkMinIntervalMs:2000}") long hithinkMinIntervalMs,
            @Symbol("${ratelimit.hithinkMaxJitterMs:300}") long hithinkMaxJitterMs) {
        this.emMinIntervalMs = emMinIntervalMs;
        this.emMaxJitterMs = emMaxJitterMs;
        this.tencentMinIntervalMs = tencentMinIntervalMs;
        this.tencentMaxJitterMs = tencentMaxJitterMs;
        this.hithinkMinIntervalMs = hithinkMinIntervalMs;
        this.hithinkMaxJitterMs = hithinkMaxJitterMs;
    }

    @Override
    public void start(Container container) {
        EmRateLimiter.INSTANCE.configure(emMinIntervalMs, emMaxJitterMs);
        TencentRateLimiter.INSTANCE.configure(tencentMinIntervalMs, tencentMaxJitterMs);
        HiThinkRateLimiter.INSTANCE.configure(hithinkMinIntervalMs, hithinkMaxJitterMs);
        LOG.info("Rate limits applied: em={}ms+jitter{}, tencent={}ms+jitter{}, hithink={}ms+jitter{}",
            emMinIntervalMs, emMaxJitterMs,
            tencentMinIntervalMs, tencentMaxJitterMs, hithinkMinIntervalMs, hithinkMaxJitterMs);
    }
}
