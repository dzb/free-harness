package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 暂停 → 自动续跑监督器：幂等、可重入、异常留痕重试、重启判定。
 *
 * <p>现场（2026-11-20 夜，全量停在 52%）：日志承诺「46s 后自动续跑」但 3 小时零动作——
 * 旧实现一个线程只处理一次且 CAS 防重入，resume 期间的再暂停被丢掉。
 */
class AutoResumeTest {

    private static DataBackfillService bare(Path dir) {
        return new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
    }

    private static void await(java.util.function.BooleanSupplier cond, long timeoutMs, String what) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); return;
            }
        }
        fail(what);
    }

    @Test
    void repeatedPauseSchedulesSingleResume(@TempDir Path dir) {
        var svc = bare(dir);
        var calls = new AtomicInteger();
        svc.setPauseRecoveryForTests(80, () -> {
            calls.incrementAndGet();
            svc.deepPaused = false;   // 模拟真实 resume 完成后 runBackfill 清暂停标志
        });

        svc.pauseForRecovery("p1", 80);
        svc.pauseForRecovery("p2", 80);   // 再次暂停：只更新 until，不叠加定时器

        await(() -> calls.get() >= 1, 3_000, "到点应自动续跑");
        try { Thread.sleep(300); } catch (InterruptedException ignored) { }
        assertEquals(1, calls.get(), "重复暂停只能触发一次续跑");
    }

    @Test
    void failedResumeIsRetriedWithError(@TempDir Path dir) {
        var svc = bare(dir);
        var calls = new AtomicInteger();
        svc.setPauseRecoveryForTests(50, () -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("boom");
            svc.deepPaused = false;
        });
        svc.setPauseRetryDelayForTests(80);

        svc.pauseForRecovery("p", 50);

        await(() -> calls.get() >= 2, 3_000, "续跑失败后必须重试（旧实现永久空转）");
    }

    @Test
    void pauseDuringResumeIsRearmed(@TempDir Path dir) {
        var svc = bare(dir);
        var calls = new AtomicInteger();
        svc.setPauseRecoveryForTests(80, () -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // 模拟 resume 跑了一会儿又撞限流 → 新暂停（旧实现此时会丢定时器）
                svc.pauseForRecovery("再次限流", 80);
            } else {
                svc.deepPaused = false;
            }
        });

        svc.pauseForRecovery("首次", 80);

        await(() -> calls.get() >= 2, 5_000, "resume 期间的新暂停必须被重新武装");
        assertEquals(2, calls.get());
    }

    @Test
    void startupResumeDecision() {
        var p = new DataBackfillService.BackfillProgress();
        p.status = "paused";
        p.pausedUntil = "2026-11-20T13:00:00Z";
        long past = java.time.Instant.parse("2026-11-20T13:10:00Z").toEpochMilli();
        long future = java.time.Instant.parse("2026-11-20T12:50:00Z").toEpochMilli();

        assertTrue(DataBackfillService.shouldResumeOnStartup(p, past), "到期未续 → 重启应续跑");
        assertFalse(DataBackfillService.shouldResumeOnStartup(p, future), "还没到点 → 等定时器");
        p.status = "running";
        assertFalse(DataBackfillService.shouldResumeOnStartup(p, past), "非 paused 不续");
        p.status = "paused";
        p.pausedUntil = null;
        assertFalse(DataBackfillService.shouldResumeOnStartup(p, past), "无暂停时间点不续");
        p.pausedUntil = "not-a-time";
        assertFalse(DataBackfillService.shouldResumeOnStartup(p, past), "坏时间不续");
    }

    @Test
    void pausedUntilIsPersistedIntoProgressJson(@TempDir Path dir) {
        var svc = bare(dir);
        svc.pauseForRecoveryForTestsNoScheduler(60_000);
        var p = new DataBackfillService.BackfillProgress();
        svc.saveProgressForTests(p);
        assertNotNull(p.pausedUntil, "暂停时间点必须随进度落盘（重启判定用）");
        assertTrue(p.toJson().containsKey("pausedUntil"));
    }
}
