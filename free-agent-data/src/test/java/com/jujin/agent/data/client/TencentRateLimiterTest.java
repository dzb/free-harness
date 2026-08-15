package com.jujin.agent.data.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.data.client.TencentRateLimiter;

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
}
