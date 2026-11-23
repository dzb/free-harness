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

    /** 审计回归：冷却睡眠不得占住锁 — isBlocked()/configure() 必须即时应答（备用源回退依赖它）。 */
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
            Thread.sleep(200); // 让 acquire 进入冷却等待
            // 阈值 500ms 而非 50ms：这里防的是"被冷却睡眠持锁"——真出问题时耗时会等于整段
            // 冷却（秒到分钟级），而不是几十毫秒。50ms 在机器跑全市场采集时会被调度抖动
            // 误伤（2026-11-23 实测 164ms 假红）。判据仍是量级区分，不是精确计时。
            long t0 = System.nanoTime();
            assertTrue(r.isBlocked());
            long isBlockedMs = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(isBlockedMs < 500, "isBlocked() 不得被 acquire 的冷却睡眠锁死: " + isBlockedMs + "ms");

            t0 = System.nanoTime();
            r.configure(500, 100);
            long configureMs = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(configureMs < 500, "configure() 不得被冷却睡眠锁死: " + configureMs + "ms");
            sleeping.interrupt();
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
