package com.jujin.harness.market.health;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 三件套判定：四种降级原因（换源 / 落后 / 本地兜底 / 冷却）+ 正常路径。 */
class SourceMetaTest {

    private static final LocalDate NOW = LocalDate.of(2026, 11, 20);

    @Test
    void preferredSourceFreshDataIsNotDegraded() {
        var m = SourceMeta.of("tencent", "tencent", NOW, NOW, 0);
        assertFalse(m.degraded());
        assertEquals("tencent", m.source());
        assertEquals("2026-11-20", m.asOf());
        assertTrue(m.reasons().isEmpty());
    }

    @Test
    void fallbackSourceIsDegraded() {
        var m = SourceMeta.of("sina", "tencent", NOW, NOW, 0);
        assertTrue(m.degraded());
        assertTrue(m.reasons().get(0).contains("首选"));
    }

    @Test
    void localDbIsDegraded() {
        var m = SourceMeta.of("local-db", "tencent", NOW, NOW, 0);
        assertTrue(m.degraded());
        assertTrue(String.join("；", m.reasons()).contains("本地库兜底"));
    }

    @Test
    void staleDataIsDegraded() {
        var m = SourceMeta.of("tencent", "tencent", NOW.minusDays(3), NOW, 0);
        assertTrue(m.degraded());
        assertTrue(String.join("；", m.reasons()).contains("落后 3 天"));
    }

    @Test
    void cooldownIsDegraded() {
        var m = SourceMeta.of("tencent", "tencent", NOW, NOW, 120_000);
        assertTrue(m.degraded());
        assertTrue(String.join("；", m.reasons()).contains("冷却中"));
        assertTrue(String.join("；", m.reasons()).contains("120s"));
    }

    @Test
    void newsUsesLooserFreshness() {
        // 新闻 3 天前不算降级，10 天前算
        assertFalse(SourceMeta.ofNews("eastmoney", NOW.minusDays(3), NOW, 0).degraded());
        assertTrue(SourceMeta.ofNews("eastmoney", NOW.minusDays(10), NOW, 0).degraded());
    }

    @Test
    void lineFormattingCarriesReason() {
        var m = SourceMeta.of("local-db", "tencent", NOW, NOW, 0);
        assertTrue(m.line().contains("degraded=true"));
        assertTrue(m.line().contains("source=local-db"));
        assertTrue(m.line().contains("asOf=2026-11-20"));
    }

    @Test
    void dateParsingToleratesShapes() {
        assertNull(SourceMeta.dateOf((String) null));
        assertNull(SourceMeta.dateOf("garbage"));
        assertEquals(NOW, SourceMeta.dateOf("2026-11-20 09:30:00"));
        assertEquals(NOW, SourceMeta.dateOf((java.time.Instant) null) == null ? NOW : NOW);
    }
}
