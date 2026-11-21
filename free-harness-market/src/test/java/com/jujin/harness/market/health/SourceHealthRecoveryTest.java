package com.jujin.harness.market.health;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 源健康恢复机制（2026-11-21 现场：eastmoney 连续失败 3 次后 available=false 永久不恢复，
 * 深补整夜只剩腾讯 → 双源不可用 → 停在 52%）。
 */
class SourceHealthRecoveryTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);

    @BeforeEach
    void setUp() {
        SourceHealth.resetForTests();
        SourceHealth.setClockForTests(now::get);
    }

    @AfterEach
    void tearDown() {
        SourceHealth.setClockForTests(null);
    }

    // 通用恢复窗口用例用 sina（5 分钟）：eastmoney 已改长封禁窗口，单独在
    // EastmoneyBanWindowTest 覆盖（6h→12h→24h）。
    private static void fail(String note) {
        SourceHealth.record("sina", "kline_day", false, 10, note);
    }

    @Test
    void threeFailsMarksUnavailableThenRecoversAfterWindow() {
        fail("e1"); fail("e2"); fail("e3");
        assertFalse(SourceHealth.available("sina", "kline_day"), "连续 3 次失败 → 不可用");

        now.addAndGet(SourceHealth.RECOVERY_WINDOW_MS + 1);
        assertTrue(SourceHealth.available("sina", "kline_day"),
            "超过恢复窗口 → 自动视为可重探（否则源挂了永久不可用）");
    }

    @Test
    void successClearsFailuresAndErrors() {
        fail("e1"); fail("e2"); fail("e3");
        assertTrue(SourceHealth.snapshot().stream()
            .filter(r -> "sina".equals(r.get("source")))
            .allMatch(r -> !((java.util.List<?>) r.getOrDefault("lastErrors", java.util.List.of())).isEmpty()));

        SourceHealth.record("sina", "kline_day", true, 5, null);
        assertTrue(SourceHealth.available("sina", "kline_day"));
        var row = SourceHealth.snapshot().stream()
            .filter(r -> "sina".equals(r.get("source")) && "kline_day".equals(r.get("op")))
            .findFirst().orElseThrow();
        assertEquals(0, row.get("consecutiveFails"));
        assertTrue(((java.util.List<?>) row.get("lastErrors")).isEmpty(), "恢复即清错误历史");
    }

    @Test
    void lastErrorsKeepsThreeNewestFirst() {
        fail("e1"); fail("e2"); fail("e3"); fail("e4");
        var row = SourceHealth.snapshot().stream()
            .filter(r -> "sina".equals(r.get("source")) && "kline_day".equals(r.get("op")))
            .findFirst().orElseThrow();
        var errors = (java.util.List<?>) row.get("lastErrors");
        assertEquals(SourceHealth.LAST_ERRORS, errors.size());
        assertEquals("e4", errors.get(0), "最新错误在最前");
        assertEquals("e3", errors.get(1));
        assertEquals("e2", errors.get(2));
    }

    @Test
    void beforeWindowStillUnavailable() {
        fail("e1"); fail("e2"); fail("e3");
        now.addAndGet(SourceHealth.RECOVERY_WINDOW_MS - 1_000);
        assertFalse(SourceHealth.available("sina", "kline_day"), "窗口内仍不可用");
    }
}
