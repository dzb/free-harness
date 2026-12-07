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
        assertFalse(CoverageService.isGap(1000, 996), "少 4 根 < 绝对阈值 20");
    }

    @Test
    void smallShortfallToleratedLargeIsGap() {
        // 2026-11-19 调宽到 max(20, 5%)：停牌/上市首日/退市前差异属正常
        assertFalse(CoverageService.isGap(1000, 955), "少 45 根 ≤ max(20,50) → 容差内");
        assertTrue(CoverageService.isGap(1000, 949), "少 51 根 > 50 → 缺口");
        // 小样本按绝对阈值兜底（5% 只有 10）
        assertTrue(CoverageService.isGap(200, 179), "少 21 根 > max(20,10) → 缺口");
        assertFalse(CoverageService.isGap(200, 181), "少 19 根 ≤ 20 → 容差内");
        // 停牌股典型形态（约 3% 缺失）不再误报
        assertFalse(CoverageService.isGap(2400, 2330));
    }

    @Test
    void ratioIsReportedForHumans() {
        assertEquals(1.0, CoverageService.ratio(1000, 1000));
        assertEquals(0.95, CoverageService.ratio(1000, 950));
        assertEquals(1.0, CoverageService.ratio(0, 5), "应有为 0 时不除零");
        assertEquals(1.0, CoverageService.ratio(100, 120), "实有多于应有按 1 封顶");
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

    @Test
    void latestReportStatsCountsOnlyTheNewestReportDate() {
        var rows = List.of(
            new com.jujin.harness.market.store.FundamentalsStore.CoverageRow(
                "600519", LocalDate.of(2024, 3, 31), LocalDate.of(2026, 9, 30), 11),
            new com.jujin.harness.market.store.FundamentalsStore.CoverageRow(
                "000001", LocalDate.of(2024, 3, 31), LocalDate.of(2026, 9, 30), 11),
            new com.jujin.harness.market.store.FundamentalsStore.CoverageRow(
                "000002", LocalDate.of(2024, 3, 31), LocalDate.of(2026, 6, 30), 10));
        var start = CoverageService.effectiveFirstReport(rows.get(2),
            Map.of("000002", LocalDate.of(2020, 9, 1)));
        assertEquals(LocalDate.of(2024, 3, 31), start,
            "上市日前不应把 pre-IPO 报告期算成缺失季度");
        var stats = CoverageService.latestReportStats(rows);
        assertEquals("2026-09-30", stats.get("latestReport"));
        assertEquals(2, stats.get("latestReportCovered"));
        assertEquals(0.667, CoverageService.coveredRatio(3, 2), 1e-9);
        assertEquals(0.0, CoverageService.coveredRatio(0, 0), "空宇宙不能冒充全覆盖");
    }

    // ── 报告形状（无依赖构造） ────────────────────────────────

    @Test
    void reportShapeWithEmptyDependencies() {
        var svc = new CoverageService(null, null, null, null, null, () -> 0);
        Map<String, Object> report = svc.report("CN", null);

        assertTrue(report.containsKey("universe"));
        var klineSection = (Map<?, ?>) report.get("kline");
        var klineGaps = (Map<?, ?>) klineSection.get("gaps");
        assertTrue(klineGaps.get("kinds") instanceof Map<?, ?>,
            "日线缺口必须带分类摘要");
        var fundamentalsSection = (Map<?, ?>) report.get("fundamentals");
        var finGaps = (Map<?, ?>) fundamentalsSection.get("gaps");
        assertTrue(finGaps.get("kinds") instanceof Map<?, ?>,
            "财报缺口必须带分类摘要");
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
