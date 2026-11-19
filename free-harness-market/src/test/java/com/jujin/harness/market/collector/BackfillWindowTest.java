package com.jujin.harness.market.collector;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 窗口切分：近 → 远、无缝无叠、按交易日计容、不足一窗、闰年、地板边界。
 *
 * <p>用「工作日 = 交易日」的确定性日历，不依赖真实 CN 日历（后者会被节假日叠加改写，
 * 测试跟着日历数据漂移就失去意义）。
 */
class BackfillWindowTest {

    /** 周一~周五算交易日（忽略节假日）。 */
    private static final Predicate<LocalDate> WEEKDAYS =
        d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;

    /** 回数窗口内的交易日数。 */
    private static int tradingDays(BackfillWindow.Window w) {
        int n = 0;
        for (LocalDate d = w.from(); !d.isAfter(w.to()); d = d.plusDays(1)) {
            if (WEEKDAYS.test(d)) n++;
        }
        return n;
    }

    @Test
    void splitsNearToFarWithoutGapsOrOverlaps() {
        LocalDate since = LocalDate.of(2015, 1, 1);
        LocalDate today = LocalDate.of(2026, 11, 19);

        List<BackfillWindow.Window> windows = BackfillWindow.split(since, today, 640, WEEKDAYS);

        assertTrue(windows.size() >= 4, "11 年按 640 交易日切至少 4 窗，实际 " + windows.size());
        assertEquals(today, windows.get(0).to(), "第一个窗口必须从今天开始（先补最近的）");
        assertEquals(since, windows.get(windows.size() - 1).from(), "最后一个窗口必须切到地板");
        for (int i = 0; i < windows.size(); i++) {
            assertTrue(tradingDays(windows.get(i)) <= 640,
                "窗口 " + windows.get(i) + " 超过单段上限: " + tradingDays(windows.get(i)));
            if (i > 0) {
                assertEquals(windows.get(i - 1).from().minusDays(1), windows.get(i).to(),
                    "相邻窗口必须相接（无重叠、无空隙）");
                assertTrue(windows.get(i).to().isBefore(windows.get(i - 1).to()),
                    "窗口必须从近到远");
            }
        }
    }

    @Test
    void windowEndsExactlyOnBarCountForFullWindow() {
        // 从周一起往回 5 个交易日 → 上周一；满窗不多不少
        LocalDate today = LocalDate.of(2026, 11, 13);   // 周五
        var windows = BackfillWindow.split(LocalDate.of(2026, 1, 1), today, 5, WEEKDAYS);
        assertEquals(LocalDate.of(2026, 11, 9), windows.get(0).from(), "周五往回 5 个交易日 = 本周一");
        assertEquals(5, tradingDays(windows.get(0)));
    }

    @Test
    void lessThanOneWindowIsSingleWindow() {
        LocalDate since = LocalDate.of(2026, 11, 1);
        LocalDate today = LocalDate.of(2026, 11, 13);
        var windows = BackfillWindow.split(since, today, 640, WEEKDAYS);
        assertEquals(1, windows.size());
        assertEquals(since, windows.get(0).from());
        assertEquals(today, windows.get(0).to());
    }

    @Test
    void sinceNotBeforeTodayIsEmpty() {
        LocalDate d = LocalDate.of(2026, 11, 19);
        assertTrue(BackfillWindow.split(d, d, 640, WEEKDAYS).isEmpty(), "since == today → 无需深补");
        assertTrue(BackfillWindow.split(d.plusDays(1), d, 640, WEEKDAYS).isEmpty());
        assertTrue(BackfillWindow.split(null, d, 640, WEEKDAYS).isEmpty());
        assertTrue(BackfillWindow.split(d, null, 640, WEEKDAYS).isEmpty());
    }

    @Test
    void leapDayIsHandled() {
        // 2024-02-29 是周四：跨闰日往回数交易日不能错位/死循环
        LocalDate today = LocalDate.of(2024, 3, 1);   // 周五
        var windows = BackfillWindow.split(LocalDate.of(2024, 2, 1), today, 3, WEEKDAYS);
        // 3 个交易日（含当天）：03-01(五) 02-29(四) 02-28(三) → from = 02-28
        assertEquals(LocalDate.of(2024, 2, 28), windows.get(0).from());
        assertTrue(windows.get(0).contains(LocalDate.of(2024, 2, 29)), "闰日必须在首窗内");
        // 窗口依然连续
        for (int i = 1; i < windows.size(); i++) {
            assertEquals(windows.get(i - 1).from().minusDays(1), windows.get(i).to());
        }
    }

    @Test
    void floorBoundaryClampsExactly() {
        // 地板落在窗口中段 → 最后一窗被裁到地板，不多不少
        LocalDate since = LocalDate.of(2020, 6, 10);
        var windows = BackfillWindow.split(since, LocalDate.of(2026, 11, 19), 300, WEEKDAYS);
        assertEquals(since, windows.get(windows.size() - 1).from());
        assertTrue(windows.size() > 1);
    }

    @Test
    void missingCalendarFallsBackToNaturalDays() {
        // 日历不可用（永不返回交易日）→ 按 5/7 折算兜底，仍必须前进且收敛
        Predicate<LocalDate> noCalendar = d -> false;
        var windows = BackfillWindow.split(LocalDate.of(2020, 1, 1),
            LocalDate.of(2026, 11, 19), 640, noCalendar);
        assertFalse(windows.isEmpty());
        assertEquals(LocalDate.of(2020, 1, 1), windows.get(windows.size() - 1).from());
        for (int i = 1; i < windows.size(); i++) {
            assertTrue(windows.get(i).to().isBefore(windows.get(i - 1).to()), "必须有进展");
        }
    }

    @Test
    void windowContainsIsInclusive() {
        var w = new BackfillWindow.Window(LocalDate.of(2024, 1, 1), LocalDate.of(2024, 12, 31));
        assertTrue(w.contains(LocalDate.of(2024, 1, 1)));
        assertTrue(w.contains(LocalDate.of(2024, 12, 31)));
        assertFalse(w.contains(LocalDate.of(2023, 12, 31)));
        assertFalse(w.contains(null));
    }
}
