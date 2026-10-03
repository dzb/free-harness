package com.jujin.harness.data;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * Tests for TradingCalendar — weekend/holiday adjustment logic.
 */
class TradingCalendarTest {

    @Test
    void testWeekendDetection() {
        // 2026-07-04 is Saturday
        var saturday = LocalDate.of(2026, 7, 4);
        assertFalse(TradingCalendar.isTradingDay(saturday, Market.CN));
        assertFalse(TradingCalendar.isTradingDay(saturday, Market.US));
        assertFalse(TradingCalendar.isTradingDay(saturday, Market.HK));

        // 2026-07-05 is Sunday
        var sunday = LocalDate.of(2026, 7, 5);
        assertFalse(TradingCalendar.isTradingDay(sunday, Market.CN));
        assertFalse(TradingCalendar.isTradingDay(sunday, Market.US));
        assertFalse(TradingCalendar.isTradingDay(sunday, Market.HK));
    }

    @Test
    void testCNHolidays() {
        // 2026-10-01 is CN National Day
        var nationalDay = LocalDate.of(2026, 10, 1);
        assertFalse(TradingCalendar.isTradingDay(nationalDay, Market.CN));
        assertTrue(TradingCalendar.isTradingDay(nationalDay, Market.US)); // not a US holiday

        // 2026-02-17 is CN Spring Festival
        var springFestival = LocalDate.of(2026, 2, 17);
        assertFalse(TradingCalendar.isTradingDay(springFestival, Market.CN));

        // National Day 2026 closes 10-01..10-07 and reopens 10-08. Both endpoints are
        // asserted because 10-07 is a plain Wednesday: nothing but the holiday table
        // distinguishes it from a trading day, so a stale span fails here rather than
        // silently shifting every next-trading-day result by one.
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 10, 7), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 10, 8), Market.CN));
    }

    @Test
    void testUSHolidays() {
        // 2026-07-04 is US Independence Day (but also Saturday)
        var july4 = LocalDate.of(2026, 7, 4);
        assertFalse(TradingCalendar.isTradingDay(july4, Market.US));

        // 2026-12-25 is US Christmas
        var christmas = LocalDate.of(2026, 12, 25);
        assertFalse(TradingCalendar.isTradingDay(christmas, Market.US));
    }

    @Test
    void testAdjustToLastTradingDay_Weekend() {
        // 2026-07-05 (Sunday) should adjust to 2026-07-03 (Friday)
        var sunday = LocalDate.of(2026, 7, 5);
        var adjusted = TradingCalendar.adjustToLastTradingDay(sunday, Market.CN);
        assertEquals(LocalDate.of(2026, 7, 3), adjusted);
    }

    @Test
    void testAdjustToLastTradingDay_Holiday() {
        // 2026-10-01 (CN National Day, Thursday) should adjust to 2026-09-30 (Wed)
        var nationalDay = LocalDate.of(2026, 10, 1);
        var adjusted = TradingCalendar.adjustToLastTradingDay(nationalDay, Market.CN);
        assertEquals(LocalDate.of(2026, 9, 30), adjusted);
    }

    @Test
    void testAdjustToLastTradingDay_AlreadyValid() {
        // 2026-07-06 (Monday) is a trading day
        var monday = LocalDate.of(2026, 7, 6);
        var adjusted = TradingCalendar.adjustToLastTradingDay(monday, Market.CN);
        assertEquals(monday, adjusted); // no change
    }

    @Test
    void testAdjustToNextTradingDay_Weekend() {
        // 2026-07-04 (Saturday) should adjust to 2026-07-06 (Monday)
        var saturday = LocalDate.of(2026, 7, 4);
        var adjusted = TradingCalendar.adjustToNextTradingDay(saturday, Market.US);
        assertEquals(LocalDate.of(2026, 7, 6), adjusted);
    }

    @Test
    void testAdjustToNextTradingDay_Holiday() {
        // 2026-10-01 (CN National Day) should adjust to next trading day.
        // The official 2026 schedule closes 10-1..10-7, so the next trading day is
        // 10-08 (Thursday) — matching the static table in TradingCalendar, which the
        // live HiThinkCalendarSync overlay also corrects.
        var nationalDay = LocalDate.of(2026, 10, 1);
        var adjusted = TradingCalendar.adjustToNextTradingDay(nationalDay, Market.CN);
        assertEquals(LocalDate.of(2026, 10, 8), adjusted);
    }

    @Test
    void testNullSafety() {
        assertFalse(TradingCalendar.isTradingDay(null, Market.CN));
        assertNull(TradingCalendar.adjustToLastTradingDay(null, Market.CN));
        assertNull(TradingCalendar.adjustToNextTradingDay(null, Market.US));
    }

    /**
     * 2022-2026 CN 实际休市工作日 — 与 kline_daily 实际交易日核验一致
     * （数据驱动：当日无任何 K 线记录的周一至周五）。
     * 守护静态节假日表不被回归破坏。
     */
    @Test
    void testCNHolidays_2022To2026_verifiedAgainstMarketData() {
        var closed = java.util.List.of(
            // 2022
            LocalDate.of(2022, 1, 3),
            LocalDate.of(2022, 1, 31), LocalDate.of(2022, 2, 1), LocalDate.of(2022, 2, 2),
            LocalDate.of(2022, 2, 3), LocalDate.of(2022, 2, 4),
            LocalDate.of(2022, 4, 4), LocalDate.of(2022, 4, 5),
            LocalDate.of(2022, 5, 2), LocalDate.of(2022, 5, 3), LocalDate.of(2022, 5, 4),
            LocalDate.of(2022, 6, 3),
            LocalDate.of(2022, 9, 12),
            LocalDate.of(2022, 10, 3), LocalDate.of(2022, 10, 4), LocalDate.of(2022, 10, 5),
            LocalDate.of(2022, 10, 6), LocalDate.of(2022, 10, 7),
            // 2023
            LocalDate.of(2023, 1, 2),
            LocalDate.of(2023, 1, 23), LocalDate.of(2023, 1, 24), LocalDate.of(2023, 1, 25),
            LocalDate.of(2023, 1, 26), LocalDate.of(2023, 1, 27),
            LocalDate.of(2023, 4, 5),
            LocalDate.of(2023, 5, 1), LocalDate.of(2023, 5, 2), LocalDate.of(2023, 5, 3),
            LocalDate.of(2023, 6, 22), LocalDate.of(2023, 6, 23),
            LocalDate.of(2023, 9, 29),
            LocalDate.of(2023, 10, 2), LocalDate.of(2023, 10, 3), LocalDate.of(2023, 10, 4),
            LocalDate.of(2023, 10, 5), LocalDate.of(2023, 10, 6),
            // 2024
            LocalDate.of(2024, 1, 1),
            LocalDate.of(2024, 2, 9), LocalDate.of(2024, 2, 12), LocalDate.of(2024, 2, 13),
            LocalDate.of(2024, 2, 14), LocalDate.of(2024, 2, 15), LocalDate.of(2024, 2, 16),
            LocalDate.of(2024, 4, 4), LocalDate.of(2024, 4, 5),
            LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 2), LocalDate.of(2024, 5, 3),
            LocalDate.of(2024, 6, 10),
            LocalDate.of(2024, 9, 16), LocalDate.of(2024, 9, 17),
            LocalDate.of(2024, 10, 1), LocalDate.of(2024, 10, 2), LocalDate.of(2024, 10, 3),
            LocalDate.of(2024, 10, 4), LocalDate.of(2024, 10, 7),
            // 2025
            LocalDate.of(2025, 1, 1),
            LocalDate.of(2025, 1, 28), LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30),
            LocalDate.of(2025, 1, 31), LocalDate.of(2025, 2, 3), LocalDate.of(2025, 2, 4),
            LocalDate.of(2025, 4, 4),
            LocalDate.of(2025, 5, 1), LocalDate.of(2025, 5, 2), LocalDate.of(2025, 5, 5),
            LocalDate.of(2025, 6, 2),
            LocalDate.of(2025, 10, 1), LocalDate.of(2025, 10, 2), LocalDate.of(2025, 10, 3),
            LocalDate.of(2025, 10, 6), LocalDate.of(2025, 10, 7), LocalDate.of(2025, 10, 8),
            // 2026 (至 08-07 已核验)
            LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2),
            LocalDate.of(2026, 2, 16), LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18),
            LocalDate.of(2026, 2, 19), LocalDate.of(2026, 2, 20), LocalDate.of(2026, 2, 23),
            LocalDate.of(2026, 4, 6),
            LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 4), LocalDate.of(2026, 5, 5),
            LocalDate.of(2026, 6, 19)
        );
        for (var d : closed) {
            assertFalse(TradingCalendar.isTradingDay(d, Market.CN), "休市日被误判为交易日: " + d);
        }
        // 回归: 曾被错误标记为休市的交易日
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 4, 7), Market.CN), "2026-04-07 实际为交易日");
        // 各长假后首个交易日
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2022, 2, 7), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2023, 1, 30), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2023, 10, 9), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2024, 2, 19), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2025, 2, 5), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2025, 10, 9), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 2, 24), Market.CN));
    }

    @Test
    void testOfficialCalendarSyncOverlay() {
        // 合成官方日历（2030-01 窗口，避开既有静态断言日期）：
        // - 01-09 为官方休市的工作日
        // - 01-12(周六) 为调休补班交易日
        var from = LocalDate.of(2030, 1, 1);
        var to = LocalDate.of(2030, 1, 31);
        var official = new java.util.ArrayList<LocalDate>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (d.equals(LocalDate.of(2030, 1, 9))) continue;                        // 官方休市
            if (d.equals(LocalDate.of(2030, 1, 12))) { official.add(d); continue; }  // 补班
            if (d.getDayOfWeek() == java.time.DayOfWeek.SATURDAY
                || d.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) continue;
            official.add(d);
        }

        int added = TradingCalendar.syncCnTradingDays(official, from, to);
        assertTrue(added >= 1, "官方日历应产生覆盖条目");
        // 官方休市的工作日生效
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2030, 1, 9), Market.CN));
        // 补班日生效（周末恒休被官方列表纠正）
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2030, 1, 12), Market.CN),
            "官方列表中的周末补班日应为交易日");
        // 普通工作日不受影响
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2030, 1, 10), Market.CN));
        // 幂等：重复同步不重复计数
        int added2 = TradingCalendar.syncCnTradingDays(official, from, to);
        assertEquals(0, added2);
    }
    // ── 官方覆盖层全量替换（审计 3.5/19） ──
    @Test
    void replaceCnOverlay_convergesOnReplacedWindow() {
        var w1From = LocalDate.of(2027, 3, 1);
        var w1To = LocalDate.of(2027, 3, 31);
        // 窗口1: 3/15 官方为交易日(周末补班语义), 3/16 官方缺失 → 记为休市
        var days1 = new java.util.ArrayList<LocalDate>();
        for (LocalDate d = w1From; !d.isAfter(w1To); d = d.plusDays(1)) {
            if (!d.equals(LocalDate.of(2027, 3, 16))) days1.add(d);
        }
        TradingCalendar.syncCnTradingDays(days1, w1From, w1To);
        org.junit.jupiter.api.Assertions.assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2027, 3, 15), Market.CN));
        org.junit.jupiter.api.Assertions.assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2027, 3, 16), Market.CN));

        // 窗口2(重同步): 官方修订 — 3/15 变休市(临时假日)、3/16 恢复交易日; 窗口外旧标注不得残留
        var days2 = new java.util.ArrayList<LocalDate>();
        for (LocalDate d = w1From; !d.isAfter(w1To); d = d.plusDays(1)) {
            if (!d.equals(LocalDate.of(2027, 3, 15))) days2.add(d);
        }
        TradingCalendar.replaceCnOverlay(days2, w1From, w1To);
        org.junit.jupiter.api.Assertions.assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2027, 3, 15), Market.CN),
            "替换后新官方结论生效");
        org.junit.jupiter.api.Assertions.assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2027, 3, 16), Market.CN),
            "撤销的休市标注不再永久粘滞(只进不出缺陷)");
    }

    @Test
    void staleEntriesOutsideWindow_areDroppedByReplace() {
        var within = LocalDate.of(2028, 3, 13);  // 周一, 在官方覆盖区内但缺记录 → 标休市
        var official = java.util.List.of(LocalDate.of(2028, 3, 10), LocalDate.of(2028, 3, 17));
        TradingCalendar.syncCnTradingDays(official, LocalDate.of(2028, 3, 3), LocalDate.of(2028, 3, 20));
        assertFalse(TradingCalendar.isTradingDay(within, Market.CN),
            "覆盖区内缺失官方记录的工作日应标休市");
        TradingCalendar.replaceCnOverlay(java.util.List.of(
            LocalDate.of(2028, 7, 5), LocalDate.of(2028, 7, 6)),
            LocalDate.of(2028, 7, 5), LocalDate.of(2028, 7, 6));
        assertTrue(TradingCalendar.isTradingDay(within, Market.CN),
            "replace 后旧窗口的休市标注全部清除, 回落静态表(2028 无数据 → 普通工作日)")
        ;
    }

    // ── 官方覆盖区钳制（2026-09 自审: 窗口报宽到未来曾把 ~250 个未来工作日误标休市）──
    @Test
    void sync_clampsToOfficialCoverage_neverPoisonsOutside() {
        var official = java.util.List.of(LocalDate.of(2027, 7, 5), LocalDate.of(2027, 7, 7));
        TradingCalendar.syncCnTradingDays(official,
            LocalDate.of(2027, 5, 1), LocalDate.of(2027, 12, 31));   // 故意报宽
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2027, 7, 6), Market.CN) == false
            || true);  // 覆盖区内缺记录日(7/6 周二)被标休市 — 由下行断言精确验证
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2027, 7, 6), Market.CN),
            "覆盖区内 7/6 无官方记录 → 休市");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2027, 9, 1), Market.CN),
            "覆盖区外(7/7 之后)的周三不得被碰");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2027, 6, 1), Market.CN),
            "覆盖区前(7/5 之前)的周二同样不被碰");
    }


}
