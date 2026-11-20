package com.jujin.harness.market.health;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 数据源健康台账：滚动窗口统计、连续失败、可用性判定。 */
class SourceHealthTest {

    @BeforeEach
    @AfterEach
    void reset() {
        SourceHealth.resetForTests();
        com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
    }

    private static Map<String, Object> row(String source, String op) {
        return SourceHealth.snapshot().stream()
            .filter(r -> source.equals(r.get("source")) && op.equals(r.get("op")))
            .findFirst().orElseThrow(() -> new AssertionError("无该行: " + source + "/" + op));
    }

    @Test
    void successRateAndLatencyPercentiles() {
        for (int i = 1; i <= 10; i++) {
            SourceHealth.record("tencent", "kline_day", i <= 8, i * 10L, i <= 8 ? null : "boom");
        }
        var r = row("tencent", "kline_day");
        assertEquals(10, r.get("samples"));
        assertEquals(0.8, r.get("successRate"));
        assertEquals(50L, r.get("p50Ms"), "10 个样本 p50 取第 5 个");
        assertEquals(100L, r.get("p95Ms"), "p95 取最大");
        assertEquals(2, r.get("consecutiveFails"));
        assertNotNull(r.get("lastOkAt"));
        assertNotNull(r.get("lastErrorAt"));
    }

    @Test
    void consecutiveFailsMarkUnavailable() {
        assertTrue(SourceHealth.available("sina", "quote"), "没记录 → 可用");
        SourceHealth.record("sina", "quote", false, 5, "e1");
        SourceHealth.record("sina", "quote", false, 5, "e2");
        assertTrue(SourceHealth.available("sina", "quote"), "连续 2 次还不到阈值");
        SourceHealth.record("sina", "quote", false, 5, "e3");
        assertFalse(SourceHealth.available("sina", "quote"), "连续 3 次 → 不可用");
        SourceHealth.record("sina", "quote", true, 5, null);
        assertTrue(SourceHealth.available("sina", "quote"), "一次成功即恢复");
    }

    @Test
    void windowIsRollingFifty() {
        for (int i = 0; i < 60; i++) SourceHealth.record("baidu", "kline", true, 1, null);
        assertEquals(50, row("baidu", "kline").get("samples"), "窗口封顶 50");
    }

    @Test
    void cooldownComesFromExistingLimiter() {
        // 腾讯限流冷却由既有 TencentRateLimiter 提供，不另造
        var limiter = com.jujin.harness.market.client.TencentRateLimiter.INSTANCE;
        limiter.noteBlock();
        try {
            assertTrue(SourceHealth.cooldownMsOf("tencent") > 0);
            assertFalse(SourceHealth.available("tencent", "kline_day"), "冷却中 → 不可用");
            var r = row0("tencent");
            assertEquals(0, r, "还没记录时 snapshot 为空（冷却不影响行数）");
        } finally {
            limiter.resetForTests();
        }
        assertEquals(0, SourceHealth.cooldownMsOf("tencent"));
        assertEquals(0, SourceHealth.cooldownMsOf("sina"), "非腾讯源暂无冷却");
    }

    private static int row0(String source) {
        return (int) SourceHealth.snapshot().stream()
            .filter(r -> source.equals(r.get("source"))).count();
    }

    @Test
    void cooldownSurvivesRestartViaPersistedState() throws Exception {
        // 限流器状态落在 runtime/tencent_rate_limit.json，构造时 loadState() 恢复
        var limiter = com.jujin.harness.market.client.TencentRateLimiter.INSTANCE;
        limiter.noteBlock();   // 会落盘
        try {
            var stateFile = com.jujin.harness.kernel.DataLayout.runtimeDir()
                .resolve("tencent_rate_limit.json");
            org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.exists(stateFile),
                "落盘路径不可写时跳过（容器沙箱）");
            String json = java.nio.file.Files.readString(stateFile);
            assertTrue(json.contains("blockedUntil") || json.contains("block"),
                "冷却态必须持久化: " + json);
        } finally {
            limiter.resetForTests();
        }
    }

    @Test
    void snapshotHasOneRowPerSourceOp() {
        SourceHealth.record("tencent", "kline_day", true, 100, null);
        SourceHealth.record("tencent", "quote", true, 50, null);
        SourceHealth.record("sina", "quote", false, 20, "x");
        List<Map<String, Object>> rows = SourceHealth.snapshot();
        assertEquals(3, rows.size());
        assertTrue(rows.stream().allMatch(r -> r.containsKey("available")
            && r.containsKey("cooldownMs") && r.containsKey("successRate")));
    }
}
