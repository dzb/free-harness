package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全量补数撞限流：等**实际剩余冷却** + 指数退避，而不是封控期反复敲门。
 *
 * <p>2026-11-20 实测：旧版单次等待封顶 180s，而服务端封控是 5 分钟级——每 180s 重试一次
 * 把腾讯冷却从 30s 抬到 308s。接缝（冷却来源、sleep、blocked 判定、单窗抓取）全部可注入。
 */
class RateWaitTest {

    @org.junit.jupiter.api.BeforeEach
    void resetSettings() {
        com.jujin.harness.market.collect.CollectSettings.resetBackfillTuningForTests();
        com.jujin.harness.market.health.SourceHealth.resetForTests();
    }

    private static final BackfillWindow.Window W =
        new BackfillWindow.Window(LocalDate.of(2024, 4, 1), LocalDate.of(2024, 9, 30));

    private static DataBackfillService bare(Path dir) {
        var svc = new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        svc.setCancelSliceForTests(1_000_000L);   // 默认一整段一次睡；取消用例单独调小
        return svc;
    }

    @Test
    void waitUsesActualCooldownWithout180sCap(@TempDir Path dir) {
        var svc = bare(dir);
        var sleeps = new ArrayList<Long>();
        // 实测封控剩余冷却 308s（旧版会截成 180s → 封控期反复敲门）
        svc.setRateHooksForTests(() -> 308_255L, sleeps::add, () -> false);
        int[] calls = {0};
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            if (calls[0] == 1) throw new DataBackfillService.RateLimitedException("rate-limited");
            return 3;
        });

        assertEquals(3, assertDoesNotThrow(() -> svc.deepenOne("600519", W)));
        assertEquals(1, sleeps.size());
        long wait = sleeps.get(0);
        assertTrue(wait >= 308_255L && wait <= (long) (308_255L * 1.2) + 1,
            "等待必须取实际剩余冷却（+0–20% 抖动），不能被 180s 截断: " + wait);
    }

    @Test
    void consecutiveRateLimitsDoubleTheWait(@TempDir Path dir) {
        var svc = bare(dir);
        var sleeps = new ArrayList<Long>();
        svc.setRateHooksForTests(() -> 100_000L, sleeps::add, () -> false);
        int[] calls = {0};
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            if (calls[0] <= 3) throw new DataBackfillService.RateLimitedException("rate-limited");
            return 5;
        });

        assertEquals(5, assertDoesNotThrow(() -> svc.deepenOne("600519", W)));
        assertEquals(3, sleeps.size(), "三次限流三次退避");
        assertWithin(sleeps.get(0), 100_000L, "Lv.1 = 1×剩余冷却");
        assertWithin(sleeps.get(1), 200_000L, "Lv.2 = 2×");
        assertWithin(sleeps.get(2), 400_000L, "Lv.3 = 4×");
        assertTrue(sleeps.get(0) < sleeps.get(1) && sleeps.get(1) < sleeps.get(2), "必须递增");
        assertEquals(com.jujin.harness.market.collect.CollectSettings.DEFAULT_BACKFILL_INTERVAL_MS * 2,
            svc.apiDelayMs(), "连续 3 次限流后本任务降速（×2）");
    }

    @Test
    void threeBackoffsThenPauseWithSuggestedWait(@TempDir Path dir) {
        var svc = bare(dir);
        var sleeps = new ArrayList<Long>();
        svc.setRateHooksForTests(() -> 50_000L, sleeps::add, () -> false);
        int[] calls = {0};
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            throw new DataBackfillService.RateLimitedException("rate-limited");
        });

        var e = assertThrows(DataBackfillService.RateLimitPauseException.class,
            () -> svc.deepenOne("600519", W));

        assertEquals(3, sleeps.size(), "退避 3 次后必须转暂停，不再死磕");
        assertEquals(4, calls[0], "3 次退避 + 第 4 次检测到仍限流 → 暂停");
        assertTrue(e.waitMs() >= 400_000L, "暂停时长取下一档退避（4×→8×）: " + e.waitMs());
        long left = e.waitMs() - 0;
        assertTrue(left <= DataBackfillService.MAX_RATE_WAIT_MS,
            "暂停时长也必须封顶 30 分钟");
    }

    @Test
    void pauseForRecoveryAcceptsBackoffWait(@TempDir Path dir) throws Exception {
        var svc = bare(dir);
        var fired = new AtomicBoolean(false);
        svc.setPauseRecoveryForTests(5_000, () -> fired.set(true));

        long before = System.currentTimeMillis();
        svc.pauseForRecovery("限流退避 3 次仍被限流", 2_000);

        long until = svc.pausedUntil();
        assertTrue(until >= before + 1_500 && until <= before + 3_500,
            "pausedUntil 必须按传入的退避值：" + (until - before));
        assertNotNull(svc.pausedUntilIso());
        assertTrue(svc.pausedReason().contains("自动续跑"), svc.pausedReason());
        assertTrue(svc.deepPaused);
    }

    @Test
    void blockedTencentRoutesToEastmoneyWithoutTencentRequest(@TempDir Path dir) {
        var svc = bare(dir);
        svc.setRateHooksForTests(() -> 10_000L, ms -> { }, () -> true);   // 腾讯封控中
        var tencentCalls = new AtomicInteger();
        var eastmoneyCalls = new AtomicInteger();
        svc.setFetchersForTests(
            (code, from, to) -> { tencentCalls.incrementAndGet(); return List.of(); },
            (code, from, to) -> { eastmoneyCalls.incrementAndGet(); return List.of(); });

        assertDoesNotThrow(() -> svc.fetchDeepBars("600519",
            LocalDate.of(2019, 1, 1), LocalDate.of(2019, 12, 31)));
        assertEquals(0, tencentCalls.get(), "腾讯封控期间不得发任何腾讯请求");
        assertEquals(1, eastmoneyCalls.get(), "直接走东财备源");
        assertEquals("eastmoney", svc.currentSource());
    }

    @Test
    void bothSourcesUnavailableThrowsNoSourceWithoutRequests(@TempDir Path dir) {
        var svc = bare(dir);
        svc.setRateHooksForTests(() -> 10_000L, ms -> { }, () -> true);   // 腾讯封控
        for (int i = 0; i < 3; i++) {   // 东财连续失败 → 健康度判不可用
            com.jujin.harness.market.health.SourceHealth.record(
                "eastmoney", "kline_day", false, 1, "boom");
        }
        var calls = new AtomicInteger();
        svc.setFetchersForTests(
            (code, from, to) -> { calls.incrementAndGet(); return List.of(); },
            (code, from, to) -> { calls.incrementAndGet(); return List.of(); });

        // 双源不可用 ≠ 限流：抛 NoSource（调用方立即暂停，不走退避循环）
        var e = assertThrows(DataBackfillService.NoSourceAvailableException.class,
            () -> svc.fetchDeepBars("600519", LocalDate.of(2019, 1, 1), LocalDate.of(2019, 12, 31)));
        assertTrue(e.getMessage().contains("暂无可用深源"), e.getMessage());
        assertEquals(0, calls.get(), "两个源都不可用时一个请求都不发");
    }

    @Test
    void realFailuresStillPropagateToCaller(@TempDir Path dir) {
        var svc = bare(dir);
        svc.setRateHooksForTests(() -> 1_000L, ms -> { }, () -> false);
        svc.setWindowAttemptForTests((code, w) -> {
            throw new IllegalStateException("boom");
        });

        var e = assertThrows(IllegalStateException.class, () -> svc.deepenOne("600519", W));
        assertEquals("boom", e.getMessage(), "非限流异常必须原样抛出（由调用方计入连续失败）");
        assertEquals(0, svc.rateLimitWaits(), "真失败不是限流");
    }

    @Test
    void pauseSchedulesAutoResume(@TempDir Path dir) throws Exception {
        var svc = bare(dir);
        var fired = new AtomicBoolean(false);
        svc.setPauseRecoveryForTests(80, () -> fired.set(true));

        svc.pauseForRecovery("深补连续失败 10 次");

        assertTrue(svc.deepPaused);
        assertNotNull(svc.pausedUntil(), "暂停必须记录自动续跑时间点");
        long deadline = System.currentTimeMillis() + 3_000;
        while (!fired.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(fired.get(), "到点必须自动续跑一次");
    }

    @Test
    void successResetsConsecutiveCountSoNoPause(@TempDir Path dir) {
        var svc = bare(dir);
        List<Long> sleeps = new ArrayList<>();
        svc.setRateHooksForTests(() -> 1_000L, sleeps::add, () -> false);
        int[] calls = {0};
        // 每次成功都会清零：两轮各 2 次限流 + 1 次成功 → 永不触发暂停
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            if (calls[0] % 3 != 0) throw new DataBackfillService.RateLimitedException("rate-limited");
            return 1;
        });

        assertDoesNotThrow(() -> svc.deepenOne("600519", W));
        assertDoesNotThrow(() -> svc.deepenOne("000001", W));
        assertEquals(4, sleeps.size());
    }

    @Test
    void cancelInterruptsCooldownWaitPromptly(@TempDir Path dir) throws Exception {
        var svc = new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        // 每 50ms 醒一次（生产 1s），长冷却 10 分钟；sleep 用真实时间
        svc.setCancelSliceForTests(50);
        svc.setRateHooksForTests(() -> 600_000L, ms -> {
            try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, () -> false);
        svc.setWindowAttemptForTests((code, w) -> {
            throw new DataBackfillService.RateLimitedException("rate-limited");
        });

        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var t0 = System.currentTimeMillis();
        Thread worker = Thread.ofVirtual().start(() -> {
            try { svc.deepenOne("600519", W); }
            catch (Throwable e) { error.set(e); }
        });
        Thread.sleep(120);          // 让它进入冷却等待
        svc.cancel();
        worker.join(1_500);
        long elapsed = System.currentTimeMillis() - t0;

        assertFalse(worker.isAlive(), "取消后冷却等待必须尽快返回（实际 " + elapsed + "ms）");
        assertTrue(error.get() instanceof DataBackfillService.BackfillCancelledException,
            "取消应抛 BackfillCancelledException，实际: " + error.get());
        assertTrue(elapsed < 1_500, "≤1.5s 内返回（实际 " + elapsed + "ms）");
    }

    private static void assertWithin(long actual, long base, String what) {
        assertTrue(actual >= base && actual <= (long) (base * 1.2) + 1,
            what + "：期望 " + base + "~" + (long) (base * 1.2) + "，实际 " + actual);
    }
}
