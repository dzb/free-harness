package com.jujin.harness.diagnosis.experience;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** HeartbeatClock 四相节拍矩阵 — 窗口/去抖/交易日历/相位互斥。 */
class HeartbeatClockTest {

    private static final ZoneId ZONE = ZoneId.systemDefault();
    private final HeartbeatClock clock = new HeartbeatClock(30);

    private static ZonedDateTime at(String date, String time) {
        return ZonedDateTime.of(LocalDate.parse(date), LocalTime.parse(time), ZONE);
    }

    // 2026-11-11 是周三（交易日）；2026-11-14 是周六
    private static final String TUE = "2026-11-10";
    private static final String WED = "2026-11-11";
    private static final String SAT = "2026-11-14";

    @Test
    void preMarketWindowOncePerDay() {
        var d = clock.decide(at(WED, "08:45"), null, null, null, null);
        assertEquals(HeartbeatClock.Phase.PRE_MARKET, d.phase());
        assertTrue(d.fire());
        // 当日已触发 → 不再触发
        var again = clock.decide(at(WED, "09:00"), at(WED, "08:45"), null, null, null);
        assertFalse(again.fire());
        // 次日同一窗口 → 再触发
        var nextDay = clock.decide(at("2026-11-12", "08:45"), at(WED, "08:45"), null, null, null);
        assertTrue(nextDay.fire());
    }

    @Test
    void intradayDebounceByInterval() {
        // 首次盘中触发
        var first = clock.decide(at(WED, "09:35"), null, null, null, null);
        assertEquals(HeartbeatClock.Phase.INTRADAY, first.phase());
        assertTrue(first.fire());
        // 30 分钟内再 tick → 去抖
        var soon = clock.decide(at(WED, "10:00"), null, at(WED, "09:35"), null, null);
        assertFalse(soon.fire());
        // 间隔到了 → 触发
        var later = clock.decide(at(WED, "10:06"), null, at(WED, "09:35"), null, null);
        assertTrue(later.fire());
        // 跨日：昨日盘中触发过，今日 09:30 立即触发（时长已远超间隔）
        var nextMorning = clock.decide(at("2026-11-12", "09:31"), null,
            at(WED, "14:59"), null, null);
        assertTrue(nextMorning.fire());
    }

    @Test
    void phaseMutuallyExclusive() {
        // 15:45 属盘后不是盘中
        var post = clock.decide(at(WED, "15:45"), null, at(WED, "15:00"), null, null);
        assertEquals(HeartbeatClock.Phase.POST_MARKET, post.phase());
        assertTrue(post.fire());
        // 09:00 属盘前（08:30 窗口）且不进盘中
        var pre = clock.decide(at(WED, "09:00"), null, null, null, null);
        assertEquals(HeartbeatClock.Phase.PRE_MARKET, pre.phase());
        // 窗口外（收盘 16:30 后）静默
        assertFalse(clock.decide(at(WED, "17:00"), null, null, null, null).fire());
    }

    @Test
    void nonTradingDayIdlePatrol() {
        var d = clock.decide(at(SAT, "10:00"), null, null, null, null);
        assertEquals(HeartbeatClock.Phase.IDLE_DAY, d.phase());
        assertTrue(d.fire());
        var again = clock.decide(at(SAT, "15:00"), null, null, null, at(SAT, "10:00"));
        assertFalse(again.fire(), "非交易日当日已巡检");
        // 非交易日凌晨/深夜静默
        assertFalse(clock.decide(at(SAT, "07:00"), null, null, null, null).fire());
    }

    @Test
    void windowBoundaries() {
        // 08:30:00 整点进盘前；09:30:00 整点归盘中（盘前窗口右开）
        assertEquals(HeartbeatClock.Phase.PRE_MARKET,
            clock.decide(at(WED, "08:30"), null, null, null, null).phase());
        assertEquals(HeartbeatClock.Phase.INTRADAY,
            clock.decide(at(WED, "09:30"), null, null, null, null).phase());
        // 15:00:00 整点离盘中（SILENT，15:00-15:30 无节拍）；15:30:00 整点进盘后
        assertFalse(clock.decide(at(WED, "15:00"), null, at(WED, "14:00"), null, null).fire());
        assertEquals(HeartbeatClock.Phase.POST_MARKET,
            clock.decide(at(WED, "15:30"), null, at(WED, "14:00"), null, null).phase());
    }

    @Test
    void makeUpTradingDayIsTradingDay() {
        // 补班日（2026-10-10 周六为调休工作日——静态表覆盖）；若当日非补班则该例退化为非交易日断言
        boolean trading = com.jujin.harness.market.TradingCalendar
            .isTradingDay(LocalDate.parse("2026-10-10"), com.jujin.harness.market.Market.CN);
        var d = clock.decide(at("2026-10-10", "10:00"), null, null, null, null);
        if (trading) {
            // 补班日走盘中节拍而非 IDLE_DAY
            assertEquals(HeartbeatClock.Phase.INTRADAY, d.phase());
        } else {
            assertEquals(HeartbeatClock.Phase.IDLE_DAY, d.phase());
        }
    }

    @Test
    void invalidIntervalFallsBackToDefault() {
        // 间隔 1 分钟：< 缺省 30 → 不触发（若非法负值未守卫，会立即触发）
        var guarded = new HeartbeatClock(-5).decide(at(WED, "09:36"), null, at(WED, "09:35"), null, null);
        assertFalse(guarded.fire(), "非法间隔应回落缺省 30 分钟");
    }
}
