package com.jujin.harness.market.service;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/** 覆盖与缺口：阈值判定、逐段定位、季度折算（纯逻辑，不碰数据库）。 */
class CoverageServiceTest {

    private static final Predicate<LocalDate> WEEKDAYS =
        d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;

    // ── 缺口阈值 ────────────────────────────────────────────

    @Test
    void continuousDataIsNotAGap() {
        assertFalse(CoverageService.isGap(1000, 1000), "一根不差当然不是缺口");
        assertFalse(CoverageService.isGap(1000, 996), "少 4 根 < 绝对阈值 5");
    }

    @Test
    void smallShortfallToleratedLargeIsGap() {
        // 1000 根少 5 根：阈值是 max(5, 10)=10 → 不算
        assertFalse(CoverageService.isGap(1000, 995));
        // 少 11 根 > 10 → 缺口
        assertTrue(CoverageService.isGap(1000, 989));
        // 小样本按绝对阈值兜底（1% 只有 0）
        assertTrue(CoverageService.isGap(200, 194), "少 6 根 > max(5,2) → 缺口");
        assertFalse(CoverageService.isGap(200, 196), "少 4 根 ≤ 5 → 容差内");
    }

    @Test
    void moreBarsThanTradingDaysIsNotAGap() {
        // 实际比"应有"还多（历法缺失/补录）时不能误判成缺口
        assertFalse(CoverageService.isGap(100, 120));
        assertFalse(CoverageService.isGap(0, 0));
    }

    // ── 逐段定位 ────────────────────────────────────────────

    @Test
    void missingSegmentsMergeAdjacentTradingDays() {
        // 2026-11-02(一) ~ 2026-11-13(五)：缺 11-04~11-06（连续三天）
        var present = List.of(
            LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3),
            LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10),
            LocalDate.of(2026, 11, 11), LocalDate.of(2026, 11, 12), LocalDate.of(2026, 11, 13));
        var segs = CoverageService.missingSegments(present,
            LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 13), WEEKDAYS);

        assertEquals(1, segs.size(), "连续缺失必须合并成一段: " + segs);
        assertEquals("2026-11-04", segs.get(0).get("from"));
        assertEquals("2026-11-06", segs.get(0).get("to"));
    }

    @Test
    void missingSegmentsSplitsOnPresentDay() {
        // 缺 11-03、有 11-04、缺 11-05 → 两段
        var present = List.of(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 4),
            LocalDate.of(2026, 11, 6));
        var segs = CoverageService.missingSegments(present,
            LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 6), WEEKDAYS);
        assertEquals(2, segs.size(), "有数据的日子必须切开缺口: " + segs);
        assertEquals("2026-11-03", segs.get(0).get("from"));
        assertEquals("2026-11-05", segs.get(1).get("from"));
    }

    @Test
    void missingSegmentsIgnoresNonTradingDays() {
        // 周末不算缺口：11-07(六) 11-08(日) 不产生段
        var present = List.of(LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 9));
        var segs = CoverageService.missingSegments(present,
            LocalDate.of(2026, 11, 6), LocalDate.of(2026, 11, 9), WEEKDAYS);
        assertTrue(segs.isEmpty(), "周末不是交易日，不能报缺口");
    }

    @Test
    void continuousSeriesHasNoSegment() {
        var present = List.of(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 3),
            LocalDate.of(2026, 11, 4));
        assertTrue(CoverageService.missingSegments(present,
            LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 4), WEEKDAYS).isEmpty());
    }

    // ── 交易日前缀和 ────────────────────────────────────────

    @Test
    void tradingDayPrefixCountsInclusiveRange() {
        var prefix = new CoverageService.TradingDayPrefix(
            LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 13), WEEKDAYS);
        // 11-02 ~ 11-06 共 5 个工作日
        assertEquals(5, prefix.count(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 6)));
        assertEquals(10, prefix.count(LocalDate.of(2026, 11, 2), LocalDate.of(2026, 11, 13)));
        assertEquals(1, prefix.count(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 9)));
        assertEquals(0, prefix.count(LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 8)),
            "整段周末 → 0 个交易日");
        assertEquals(0, prefix.count(null, LocalDate.of(2026, 11, 9)));
        assertEquals(0, prefix.count(LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 9)));
    }

    // ── 季度折算 ────────────────────────────────────────────

    @Test
    void quartersBetweenCountsInclusiveQuarters() {
        assertEquals(1, CoverageService.quartersBetween(
            LocalDate.of(2026, 3, 31), LocalDate.of(2026, 3, 31)));
        assertEquals(2, CoverageService.quartersBetween(
            LocalDate.of(2026, 3, 31), LocalDate.of(2026, 6, 30)));
        assertEquals(5, CoverageService.quartersBetween(
            LocalDate.of(2025, 3, 31), LocalDate.of(2026, 3, 31)), "跨 4 个季度 = 5 个报告期");
        assertEquals(0, CoverageService.quartersBetween(
            LocalDate.of(2026, 6, 30), LocalDate.of(2026, 3, 31)));
        assertEquals(0, CoverageService.quartersBetween(null, LocalDate.of(2026, 3, 31)));
    }

    // ── 报告形状（无依赖构造） ────────────────────────────────

    @Test
    void reportShapeWithEmptyDependencies() {
        var svc = new CoverageService(null, null, null, null, null, () -> 0);
        Map<String, Object> report = svc.report("CN", null);

        assertTrue(report.containsKey("universe"));
        for (String topic : List.of("kline", "fundamentals", "news", "fundflow", "announcements")) {
            assertTrue(report.containsKey(topic), "报告缺 section: " + topic);
        }
        @SuppressWarnings("unchecked")
        var kline = (Map<String, Object>) report.get("kline");
        assertNull(kline.get("earliest"));
        assertEquals(0, kline.get("covered"));
        @SuppressWarnings("unchecked")
        var gaps = (Map<String, Object>) kline.get("gaps");
        assertEquals(0, gaps.get("total"));
    }

    @Test
    void codeReportHasCodeAndSections() {
        var svc = new CoverageService(null, null, null, null, null, () -> 0);
        Map<String, Object> report = svc.report("CN", "600519");
        assertEquals("600519", report.get("code"));
        assertTrue(report.containsKey("kline"));
        assertTrue(report.containsKey("fundamentals"));
    }
}
