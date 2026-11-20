package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全量补数撞限流 → 等冷却续跑（不是暂停/不计失败）。
 *
 * <p>接缝：冷却来源、sleep、blocked 判定、单窗抓取全部可注入——本类不碰网络、不真睡。
 */
class RateWaitTest {

    private static final BackfillWindow.Window W =
        new BackfillWindow.Window(LocalDate.of(2024, 4, 1), LocalDate.of(2024, 9, 30));

    private static DataBackfillService bare(Path dir) {
        return new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
    }

    @Test
    void rateLimitedWaitsThenContinuesSameWindow(@TempDir Path dir) {
        var svc = bare(dir);
        var sleeps = new ArrayList<Long>();
        svc.setRateHooksForTests(() -> 30_000L, sleeps::add, () -> true);
        int[] calls = {0};
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            if (calls[0] <= 2) throw new DataBackfillService.RateLimitedException("rate-limited");
            return 7;
        });

        int bars = assertDoesNotThrow(() -> svc.deepenOne("600519", W));

        assertEquals(7, bars, "限流后必须重试同一窗口并拿到结果");
        assertEquals(3, calls[0], "两次限流 + 一次成功");
        assertEquals(2, sleeps.size(), "每次限流等一次冷却");
        for (long ms : sleeps) {
            assertTrue(ms >= 30_000 && ms <= 30_500, "按剩余冷却等待（含少量抖动）: " + ms);
        }
        assertEquals(2, svc.rateLimitWaits());
        assertEquals(200, svc.apiDelayMs(), "未到降速阈值，间隔保持 200ms");
    }

    @Test
    void waitIsCappedAt180sAndSlowdownKicksIn(@TempDir Path dir) {
        var svc = bare(dir);
        var sleeps = new ArrayList<Long>();
        svc.setRateHooksForTests(() -> 600_000L, sleeps::add, () -> true);
        int[] calls = {0};
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            if (calls[0] <= 3) throw new DataBackfillService.RateLimitedException("rate-limited");
            return 5;
        });

        assertEquals(5, assertDoesNotThrow(() -> svc.deepenOne("600519", W)));
        assertEquals(3, sleeps.size());
        for (long ms : sleeps) {
            assertTrue(ms <= DataBackfillService.MAX_RATE_WAIT_MS + 500,
                "单次等待必须封顶 180s: " + ms);
        }
        assertEquals(DataBackfillService.SLOW_API_DELAY_MS, svc.apiDelayMs(),
            "连续 3 次限流 → 本任务降速");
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
    void pauseSchedulesAutoResumeWithPausedUntil(@TempDir Path dir) throws Exception {
        var svc = bare(dir);
        var fired = new AtomicBoolean(false);
        svc.setPauseRecoveryForTests(80, () -> fired.set(true));

        svc.pauseForRecovery("深补连续失败 10 次");

        assertTrue(svc.deepPaused);
        assertNotNull(svc.pausedUntil(), "暂停必须记录自动续跑时间点");
        assertNotNull(svc.pausedUntilIso());
        assertTrue(svc.pausedReason().contains("自动续跑"), svc.pausedReason());

        long deadline = System.currentTimeMillis() + 3_000;
        while (!fired.get() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(fired.get(), "到点必须自动续跑一次");
    }

    @Test
    void successResetsConsecutiveRateLimitCount(@TempDir Path dir) {
        var svc = bare(dir);
        List<Long> sleeps = new ArrayList<>();
        svc.setRateHooksForTests(() -> 1_000L, sleeps::add, () -> true);
        int[] calls = {0};
        // 两次限流→成功（清零）→再来两次限流→成功：不触发降速
        svc.setWindowAttemptForTests((code, w) -> {
            calls[0]++;
            if (calls[0] % 3 != 0) throw new DataBackfillService.RateLimitedException("rate-limited");
            return 1;
        });

        assertDoesNotThrow(() -> svc.deepenOne("600519", W));
        assertDoesNotThrow(() -> svc.deepenOne("000001", W));

        assertEquals(200, svc.apiDelayMs(), "成功会清零连续计数，不应降速");
        assertEquals(4, sleeps.size());
    }
}
