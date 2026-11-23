package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TencentRateLimiter 自适应防封逻辑 — 基础间隔、封禁逐级退避、解封缓慢恢复。
 */
class TencentRateLimiterTest {

    @Test
    void configureControlsSpacing() throws InterruptedException {
        var r = TencentRateLimiter.INSTANCE;
        r.configure(50, 0);
        long t0 = System.nanoTime();
        r.acquire();
        r.acquire();
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(elapsedMs >= 50, "两个 acquire 之间应至少间隔 baseInterval: " + elapsedMs);
    }

    @Test
    void blockEscalatesAndRecovers() {
        var r = TencentRateLimiter.INSTANCE;
        r.resetForTests();
        int level0 = r.blockLevel();
        try {
            r.noteBlock();
            assertEquals(1, r.blockLevel(), "首次封禁升到 level 1");
            assertTrue(r.isBlocked(), "封禁后应立即熔断");

            r.noteBlock();
            assertEquals(2, r.blockLevel(), "再次封禁升到 level 2");
            assertTrue(r.isBlocked());

            // 解封后需连续成功 RECOVERY_SUCCESSES 次才降一级
            for (int i = 0; i < TencentRateLimiter.RECOVERY_SUCCESSES; i++) r.noteSuccess();
            assertEquals(1, r.blockLevel(), "连续成功降一级");
            for (int i = 0; i < TencentRateLimiter.RECOVERY_SUCCESSES; i++) r.noteSuccess();
            assertEquals(0, r.blockLevel(), "再连续成功回到正常");
        } finally {
            // 恢复初始级别（清空状态文件副作用）
            while (r.blockLevel() > level0) {
                for (int i = 0; i < TencentRateLimiter.RECOVERY_SUCCESSES; i++) r.noteSuccess();
            }
        }
    }

    /**
     * 审计回归：冷却睡眠不得占住锁 — isBlocked()/configure() 必须即时应答（备用源回退依赖它）。
     *
     * <p><b>为什么用 latch 而不是墙钟阈值</b>：这个用例防的是"被冷却睡眠持锁"——真出问题时
     * 调用会卡住整段冷却（秒到分钟级）。用 `耗时 < Nms` 判定是**结构性脆弱**的：机器一忙，
     * 调度抖动就能假红（2026-11-23 实测 164ms，阈值当时是 50ms；改成 500ms 只是把这一天推后）。
     * 换成"另一个线程能否在 2 秒内完成"，只要没被锁死就必然通过，与机器快慢无关；
     * 而真死锁时 2 秒必定超时——**判据从"够不够快"变成"通不通"**。
     */
    @Test
    void statusQueriesStayResponsiveDuringCooldownSleep() throws Exception {
        var r = TencentRateLimiter.INSTANCE;
        r.resetForTests();
        int level0 = r.blockLevel();
        r.noteBlock();
        try {
            var sleeping = Thread.ofVirtual().start(() -> {
                try { r.acquire(); } catch (InterruptedException ignored) { }
            });
            // 只等 acquire 进冷却（不是判据）：即便它起步慢，下面的 latch 断言照样成立
            Thread.sleep(200);
            assertTrue(r.isBlocked(), "前提：此时应处于熔断态");

            // isBlocked()：另起线程调用，能在一个很宽的时限内完成 = 没被锁死
            var blockedDone = new java.util.concurrent.CountDownLatch(1);
            Thread.ofVirtual().start(() -> { r.isBlocked(); blockedDone.countDown(); });
            assertTrue(blockedDone.await(2, java.util.concurrent.TimeUnit.SECONDS),
                "isBlocked() 被 acquire 的冷却睡眠锁死（2s 未返回）");

            // configure()：同上
            var configureDone = new java.util.concurrent.CountDownLatch(1);
            Thread.ofVirtual().start(() -> { r.configure(500, 100); configureDone.countDown(); });
            assertTrue(configureDone.await(2, java.util.concurrent.TimeUnit.SECONDS),
                "configure() 被 acquire 的冷却睡眠锁死（2s 未返回）");

            sleeping.interrupt();
            sleeping.join(java.time.Duration.ofSeconds(2));
            assertFalse(sleeping.isAlive(), "acquire 线程被中断后应及时退出");
        } finally {
            while (r.blockLevel() > level0) {
                for (int i = 0; i < TencentRateLimiter.RECOVERY_SUCCESSES; i++) r.noteSuccess();
            }
        }
    }

    /** 审计回归：垃圾 code 的上游 4xx 不得升级全局熔断（数据可用性 DoS 面）；风控码才计。 */
    @Test
    void noteStatusOnlyPenalizesRiskControlCodes() {
        var r = TencentRateLimiter.INSTANCE;
        r.resetForTests();
        try {
            r.noteStatus(400);
            r.noteStatus(404);
            assertEquals(0, r.blockLevel(), "参数类 4xx 不惩罚全局限流器");
            r.noteStatus(429);
            assertEquals(1, r.blockLevel(), "429 限流应升级");
            r.noteStatus(501);
            assertEquals(2, r.blockLevel(), "501 风控应升级");
        } finally {
            r.resetForTests();
        }
    }
}
