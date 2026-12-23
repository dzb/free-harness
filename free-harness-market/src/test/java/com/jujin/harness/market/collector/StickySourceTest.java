package com.jujin.harness.market.collector;

import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.client.TencentRateLimiter;
import com.jujin.harness.market.health.SourceHealth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 粘性降级：冷却一过又回头撞腾讯 → 封控升级循环（实测 12:47 全量）。
 * 连续 2 次限流（或封控等级 ≥2）→ 本任务内改用东财，到期允许一次腾讯试探。
 */
class StickySourceTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final AtomicBoolean blocked = new AtomicBoolean(false);

    @BeforeEach
    void reset() {
        CollectSettings.resetBackfillTuningForTests();
        SourceHealth.resetForTests();
        TencentRateLimiter.INSTANCE.resetForTests();
    }

    @AfterEach
    void resetAfter() {
        TencentRateLimiter.INSTANCE.resetForTests();
    }

    private DataBackfillService service(Path dir) {
        var svc = new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        svc.setRateHooksForTests(() -> 0L, ms -> { }, blocked::get);
        svc.setClockForTests(now::get);
        return svc;
    }

    @Test
    void twoRateLimitsStickToEastmoneyFor30Minutes(@TempDir Path dir) {
        var svc = service(dir);
        svc.noteTencentRateLimit();
        assertFalse(svc.eastmoneySticky(), "单次限流还不切");

        svc.noteTencentRateLimit();
        assertTrue(svc.eastmoneySticky());
        assertEquals(now.get() + CollectSettings.DEFAULT_TENCENT_RETRY_AFTER_MS,
            svc.preferEastmoneyUntilMs());

        // 冷却已结束（blocked=false）也不回腾讯
        assertFalse(svc.tencentUsable(), "粘性期内即使冷却结束也走东财");
        assertEquals(KLineSourceRouter.Source.EASTMONEY,
            KLineSourceRouter.choose(svc.tencentUsable(), svc.eastmoneyUsable()).source());
    }

    @Test
    void singleLevel2BlockAlsoSticks(@TempDir Path dir) {
        var svc = service(dir);
        TencentRateLimiter.INSTANCE.noteBlock();
        TencentRateLimiter.INSTANCE.noteBlock();   // level 2
        assertEquals(2, TencentRateLimiter.INSTANCE.blockLevel());

        svc.noteTencentRateLimit();                 // 一次就够（level ≥2）
        assertTrue(svc.eastmoneySticky());
    }

    @Test
    void expiryAllowsTencentProbeAndSuccessRestores(@TempDir Path dir) {
        var svc = service(dir);
        svc.noteTencentRateLimit();
        svc.noteTencentRateLimit();
        assertFalse(svc.tencentUsable());

        now.addAndGet(CollectSettings.DEFAULT_TENCENT_RETRY_AFTER_MS + 1);
        assertTrue(svc.tencentUsable(), "到期允许一次腾讯试探");

        svc.noteTencentSuccess();
        assertFalse(svc.eastmoneySticky(), "试探成功 → 恢复腾讯为主源");
        assertEquals(0, svc.preferEastmoneyUntilMs());
    }

    @Test
    void probeFailureDoublesAndCapsTheWindow(@TempDir Path dir) {
        var svc = service(dir);
        svc.stickToEastmoney(false);
        long first = svc.preferEastmoneyUntilMs() - now.get();
        assertEquals(CollectSettings.DEFAULT_TENCENT_RETRY_AFTER_MS, first);

        svc.stickToEastmoney(true);
        assertEquals(first * 2, svc.preferEastmoneyUntilMs() - now.get(), "试探失败 → 顺延加倍");
        svc.stickToEastmoney(true);
        assertEquals(first * 4, svc.preferEastmoneyUntilMs() - now.get());
        svc.stickToEastmoney(true);
        assertEquals(7_200_000L, svc.preferEastmoneyUntilMs() - now.get(), "封顶 2 小时");
    }

    @Test
    void stickyRoutesFetchesToEastmoneyOnly(@TempDir Path dir) {
        var svc = service(dir);
        svc.noteTencentRateLimit();
        svc.noteTencentRateLimit();
        var tencentCalls = new AtomicInteger();
        var eastmoneyCalls = new AtomicInteger();
        svc.setFetchersForTests(
            (code, from, to) -> { tencentCalls.incrementAndGet(); return java.util.List.of(); },
            (code, from, to) -> { eastmoneyCalls.incrementAndGet(); return java.util.List.of(); });

        assertDoesNotThrow(() -> svc.fetchDeepBars("600519",
            LocalDate.of(2019, 1, 1), LocalDate.of(2019, 12, 31)));
        assertEquals(0, tencentCalls.get(), "粘性期内一个腾讯请求都不发");
        assertEquals(1, eastmoneyCalls.get());
        assertEquals("eastmoney", svc.currentSource());
    }

    @Test
    void retryAfterIsConfigurableAndClamped() {
        CollectSettings.setBackfillTencentRetryAfterMs(600_000L);
        assertEquals(600_000L, CollectSettings.backfillTencentRetryAfterMs());
        CollectSettings.setBackfillTencentRetryAfterMs(1L);
        assertEquals(CollectSettings.MIN_TENCENT_RETRY_AFTER_MS,
            CollectSettings.backfillTencentRetryAfterMs());
        CollectSettings.setBackfillTencentRetryAfterMs(9_999_999L);
        assertEquals(CollectSettings.MAX_TENCENT_RETRY_AFTER_MS,
            CollectSettings.backfillTencentRetryAfterMs());
    }
}
