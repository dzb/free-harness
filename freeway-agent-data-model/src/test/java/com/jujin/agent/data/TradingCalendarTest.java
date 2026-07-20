package com.jujin.agent.data;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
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
        // 2026-10-01 (CN National Day) should adjust to next trading day
        // National Day holiday spans 2026-10-01 to 2026-10-06, next trading day is 2026-10-07
        var nationalDay = LocalDate.of(2026, 10, 1);
        var adjusted = TradingCalendar.adjustToNextTradingDay(nationalDay, Market.CN);
        assertEquals(LocalDate.of(2026, 10, 7), adjusted);
    }

    @Test
    void testNullSafety() {
        assertFalse(TradingCalendar.isTradingDay(null, Market.CN));
        assertNull(TradingCalendar.adjustToLastTradingDay(null, Market.CN));
        assertNull(TradingCalendar.adjustToNextTradingDay(null, Market.US));
    }
}
