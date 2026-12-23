package com.jujin.harness.market;

import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.client.TencentRateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code collect.tencent.minIntervalMs}：解析/钳制/应用到全局限流器，以及
 * "未配置时不得改写既有 {@code ratelimit.tencentMinIntervalMs}"。
 *
 * <p>背景（2026-11-21）：三入口轮换下 2 req/s 仍把仅存可用入口打到 501，
 * 恢复期需要以 1 req/s 慢速补齐。
 */
class TencentRateSettingTest {

    private static final long RESET_INTERVAL_MS = 500L;
    private static final long RESET_JITTER_MS = 100L;

    @BeforeEach
    void setUp() {
        CollectSettings.resetTencentRateForTests();
        TencentRateLimiter.INSTANCE.configure(RESET_INTERVAL_MS, RESET_JITTER_MS);
    }

    @AfterEach
    void tearDown() {
        CollectSettings.resetTencentRateForTests();
        TencentRateLimiter.INSTANCE.configure(RESET_INTERVAL_MS, RESET_JITTER_MS);
    }

    /** 只有最后一个参数（腾讯基础间隔）与本测试相关，其余按缺省填。 */
    private static CollectSettingsApplier applier(String tencentMinIntervalMs) {
        return new CollectSettingsApplier("2015-01-01", "false", "2000", "1000", "300000",
            "false", "1800000", "", "21600000", tencentMinIntervalMs);
    }

    @Test
    void defaultIs500AndParsingClampsTo200To5000() {
        assertEquals(500L, CollectSettings.tencentMinIntervalMs(), "缺省 500");
        assertEquals(CollectSettings.MIN_TENCENT_MIN_INTERVAL_MS,
            CollectSettings.parseLong("10", CollectSettings.DEFAULT_TENCENT_MIN_INTERVAL_MS,
                CollectSettings.MIN_TENCENT_MIN_INTERVAL_MS, CollectSettings.MAX_TENCENT_MIN_INTERVAL_MS));
        assertEquals(CollectSettings.MAX_TENCENT_MIN_INTERVAL_MS,
            CollectSettings.parseLong("60000", CollectSettings.DEFAULT_TENCENT_MIN_INTERVAL_MS,
                CollectSettings.MIN_TENCENT_MIN_INTERVAL_MS, CollectSettings.MAX_TENCENT_MIN_INTERVAL_MS));
        assertEquals(1_000L, CollectSettings.parseLong("1000",
            CollectSettings.DEFAULT_TENCENT_MIN_INTERVAL_MS,
            CollectSettings.MIN_TENCENT_MIN_INTERVAL_MS, CollectSettings.MAX_TENCENT_MIN_INTERVAL_MS));
    }

    @Test
    void explicitValueAppliedToLimiterAndJitterPreserved() {
        applier("1000").start(null);

        assertEquals(1_000L, CollectSettings.tencentMinIntervalMs());
        assertEquals(1_000L, TencentRateLimiter.INSTANCE.baseIntervalMs(), "1 req/s 生效");
        assertEquals(RESET_JITTER_MS, TencentRateLimiter.INSTANCE.jitterMs(),
            "抖动沿用既有值，不被重置");
    }

    @Test
    void outOfRangeValueClampedBeforeApplying() {
        applier("99999").start(null);
        assertEquals(CollectSettings.MAX_TENCENT_MIN_INTERVAL_MS,
            TencentRateLimiter.INSTANCE.baseIntervalMs());

        applier("1").start(null);
        assertEquals(CollectSettings.MIN_TENCENT_MIN_INTERVAL_MS,
            TencentRateLimiter.INSTANCE.baseIntervalMs());
    }

    @Test
    void unsetDoesNotOverrideExistingRatlimitValue() {
        // 既有 ratelimit.tencentMinIntervalMs=2000 已由 RateLimitApplier 应用：
        // 新键未配置时不得用默认 500 把它盖回去
        TencentRateLimiter.INSTANCE.configure(2_000L, 150L);

        applier("").start(null);

        assertEquals(2_000L, TencentRateLimiter.INSTANCE.baseIntervalMs(), "未配置 → 不改写");
        assertEquals(150L, TencentRateLimiter.INSTANCE.jitterMs());
        assertEquals(CollectSettings.DEFAULT_TENCENT_MIN_INTERVAL_MS,
            CollectSettings.tencentMinIntervalMs(), "口径仍暴露缺省值 500");
    }
}
