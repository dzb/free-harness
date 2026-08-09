package com.jujin.agent.data;

import com.jujin.agent.data.Market;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/**
 * Trading calendar — adjusts dates to last trading day.
 *
 * <p>Handles weekends and common holidays for CN/US/HK markets.
 * For CN market, holidays are statically defined (major holidays only).
 * For US/HK, weekends are excluded; full holiday calendar TBD.
 */
public final class TradingCalendar {

    private static final Logger LOG = LoggerFactory.getLogger(TradingCalendar.class);

    // CN major holidays (2022-2027) — 2022-2026 按交易所实际休市核验
    // （与 kline_daily 实际交易日一致），2027 为预估待核验。
    // 只列工作日；周末恒休由下方 weekend 检查兜底。
    private static final Set<LocalDate> CN_HOLIDAYS = Set.of(
        // 2022
        LocalDate.of(2022, 1, 3),   // 元旦
        LocalDate.of(2022, 1, 31), LocalDate.of(2022, 2, 1), LocalDate.of(2022, 2, 2), // 春节
        LocalDate.of(2022, 2, 3), LocalDate.of(2022, 2, 4),
        LocalDate.of(2022, 4, 4), LocalDate.of(2022, 4, 5),     // 清明
        LocalDate.of(2022, 5, 2), LocalDate.of(2022, 5, 3), LocalDate.of(2022, 5, 4), // 五一
        LocalDate.of(2022, 6, 3),   // 端午
        LocalDate.of(2022, 9, 12),  // 中秋
        LocalDate.of(2022, 10, 3), LocalDate.of(2022, 10, 4), LocalDate.of(2022, 10, 5), // 国庆
        LocalDate.of(2022, 10, 6), LocalDate.of(2022, 10, 7),

        // 2023
        LocalDate.of(2023, 1, 2),   // 元旦
        LocalDate.of(2023, 1, 23), LocalDate.of(2023, 1, 24), LocalDate.of(2023, 1, 25), // 春节
        LocalDate.of(2023, 1, 26), LocalDate.of(2023, 1, 27),
        LocalDate.of(2023, 4, 5),   // 清明
        LocalDate.of(2023, 5, 1), LocalDate.of(2023, 5, 2), LocalDate.of(2023, 5, 3),   // 五一
        LocalDate.of(2023, 6, 22), LocalDate.of(2023, 6, 23),   // 端午
        LocalDate.of(2023, 9, 29),  // 中秋
        LocalDate.of(2023, 10, 2), LocalDate.of(2023, 10, 3), LocalDate.of(2023, 10, 4), // 国庆
        LocalDate.of(2023, 10, 5), LocalDate.of(2023, 10, 6),

        // 2024
        LocalDate.of(2024, 1, 1),   // 元旦
        LocalDate.of(2024, 2, 9),   // 春节除夕
        LocalDate.of(2024, 2, 10), LocalDate.of(2024, 2, 11), LocalDate.of(2024, 2, 12), // 春节
        LocalDate.of(2024, 2, 13), LocalDate.of(2024, 2, 14), LocalDate.of(2024, 2, 15),
        LocalDate.of(2024, 2, 16),
        LocalDate.of(2024, 4, 4), LocalDate.of(2024, 4, 5), LocalDate.of(2024, 4, 6),     // 清明
        LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 2), LocalDate.of(2024, 5, 3),     // 五一
        LocalDate.of(2024, 6, 10),  // 端午
        LocalDate.of(2024, 9, 15), LocalDate.of(2024, 9, 16), LocalDate.of(2024, 9, 17),  // 中秋
        LocalDate.of(2024, 10, 1), LocalDate.of(2024, 10, 2), LocalDate.of(2024, 10, 3), // 国庆
        LocalDate.of(2024, 10, 4), LocalDate.of(2024, 10, 5), LocalDate.of(2024, 10, 6),
        LocalDate.of(2024, 10, 7),

        // 2025
        LocalDate.of(2025, 1, 1),   // 元旦
        LocalDate.of(2025, 1, 28), LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30), // 春节
        LocalDate.of(2025, 1, 31), LocalDate.of(2025, 2, 1), LocalDate.of(2025, 2, 2),
        LocalDate.of(2025, 2, 3), LocalDate.of(2025, 2, 4),
        LocalDate.of(2025, 4, 4), LocalDate.of(2025, 4, 5), LocalDate.of(2025, 4, 6),     // 清明
        LocalDate.of(2025, 5, 1), LocalDate.of(2025, 5, 2), LocalDate.of(2025, 5, 3),     // 五一
        LocalDate.of(2025, 5, 5),
        LocalDate.of(2025, 5, 31), LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 2),    // 端午
        LocalDate.of(2025, 10, 1), LocalDate.of(2025, 10, 2), LocalDate.of(2025, 10, 3), // 国庆
        LocalDate.of(2025, 10, 4), LocalDate.of(2025, 10, 5), LocalDate.of(2025, 10, 6),
        LocalDate.of(2025, 10, 7), LocalDate.of(2025, 10, 8),

        // 2026
        LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3),   // 元旦
        LocalDate.of(2026, 2, 16), LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18), // 春节
        LocalDate.of(2026, 2, 19), LocalDate.of(2026, 2, 20), LocalDate.of(2026, 2, 21),
        LocalDate.of(2026, 2, 23),
        LocalDate.of(2026, 4, 6),   // 清明 (2026-04-07 为交易日)
        LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 4), LocalDate.of(2026, 5, 5),     // 五一
        LocalDate.of(2026, 6, 19),  // 端午
        LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 3), // 国庆
        LocalDate.of(2026, 10, 4), LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 6),

        // 2027
        LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 2), LocalDate.of(2027, 1, 3),   // 元旦
        LocalDate.of(2027, 2, 6), LocalDate.of(2027, 2, 7), LocalDate.of(2027, 2, 8),   // 春节
        LocalDate.of(2027, 2, 9), LocalDate.of(2027, 2, 10), LocalDate.of(2027, 2, 11),
        LocalDate.of(2027, 4, 5), LocalDate.of(2027, 4, 6), LocalDate.of(2027, 4, 7),     // 清明
        LocalDate.of(2027, 5, 1), LocalDate.of(2027, 5, 2), LocalDate.of(2027, 5, 3),     // 五一
        LocalDate.of(2027, 6, 9), LocalDate.of(2027, 6, 10), LocalDate.of(2027, 6, 11),   // 端午
        LocalDate.of(2027, 10, 1), LocalDate.of(2027, 10, 2), LocalDate.of(2027, 10, 3), // 国庆
        LocalDate.of(2027, 10, 4), LocalDate.of(2027, 10, 5), LocalDate.of(2027, 10, 6)
    );

    // US major holidays (NYSE) — static for common ones
    private static final Set<LocalDate> US_HOLIDAYS = Set.of(
        // 2024
        LocalDate.of(2024, 1, 1),   // New Year
        LocalDate.of(2024, 7, 4),   // Independence Day
        LocalDate.of(2024, 12, 25), // Christmas

        // 2025
        LocalDate.of(2025, 1, 1),
        LocalDate.of(2025, 7, 4),
        LocalDate.of(2025, 12, 25),

        // 2026
        LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 7, 4),
        LocalDate.of(2026, 12, 25),

        // 2027
        LocalDate.of(2027, 1, 1),
        LocalDate.of(2027, 7, 4),
        LocalDate.of(2027, 12, 25)
    );

    // HK major holidays (HKEX) — static for common ones
    private static final Set<LocalDate> HK_HOLIDAYS = Set.of(
        // 2024
        LocalDate.of(2024, 1, 1),   // New Year
        LocalDate.of(2024, 2, 10), LocalDate.of(2024, 2, 12), LocalDate.of(2024, 2, 13), // CNY
        LocalDate.of(2024, 7, 1),   // HKSAR Day
        LocalDate.of(2024, 10, 1),  // National Day
        LocalDate.of(2024, 12, 25), LocalDate.of(2024, 12, 26), // Christmas

        // 2025
        LocalDate.of(2025, 1, 1),
        LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30), LocalDate.of(2025, 1, 31),
        LocalDate.of(2025, 7, 1),
        LocalDate.of(2025, 10, 1),
        LocalDate.of(2025, 12, 25), LocalDate.of(2025, 12, 26),

        // 2026
        LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18), LocalDate.of(2026, 2, 19),
        LocalDate.of(2026, 7, 1),
        LocalDate.of(2026, 10, 1),
        LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 26),

        // 2027
        LocalDate.of(2027, 1, 1),
        LocalDate.of(2027, 2, 6), LocalDate.of(2027, 2, 8), LocalDate.of(2027, 2, 9),
        LocalDate.of(2027, 7, 1),
        LocalDate.of(2027, 10, 1),
        LocalDate.of(2027, 12, 25), LocalDate.of(2027, 12, 27)
    );

    private TradingCalendar() {}

    /**
     * Check if the given date is a trading day.
     * @return true if weekend or holiday
     */
    public static boolean isTradingDay(LocalDate date, Market market) {
        if (date == null) return false;

        // Weekend check
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
            return false;
        }

        // Holiday check
        return switch (market) {
            case CN -> !CN_HOLIDAYS.contains(date);
            case US -> !US_HOLIDAYS.contains(date);
            case HK -> !HK_HOLIDAYS.contains(date);
        };
    }

    /**
     * Adjust to the last trading day on or before the given date.
     * If the date is a weekend or holiday, walks backward to find
     * the most recent trading day.
     *
     * @param date the target date
     * @param market the market to check holidays for
     * @return the adjusted trading day, or the original date if already valid
     */
    public static LocalDate adjustToLastTradingDay(LocalDate date, Market market) {
        if (date == null) return null;

        LocalDate adjusted = date;
        int daysBack = 0;
        final int MAX_BACKTRACK = 10; // safety limit

        while (!isTradingDay(adjusted, market) && daysBack < MAX_BACKTRACK) {
            adjusted = adjusted.minusDays(1);
            daysBack++;
        }

        if (daysBack >= MAX_BACKTRACK) {
            LOG.warn("Could not find trading day within {} days before {}, using original date",
                MAX_BACKTRACK, date);
            return date;
        }

        if (daysBack > 0) {
            LOG.debug("Adjusted {} to last trading day: {} ({} days back)",
                date, adjusted, daysBack);
        }

        return adjusted;
    }

    /**
     * Adjust to the next trading day on or after the given date.
     * If the date is a weekend or holiday, walks forward.
     */
    public static LocalDate adjustToNextTradingDay(LocalDate date, Market market) {
        if (date == null) return null;

        LocalDate adjusted = date;
        int daysForward = 0;
        final int MAX_FORWARD = 10;

        while (!isTradingDay(adjusted, market) && daysForward < MAX_FORWARD) {
            adjusted = adjusted.plusDays(1);
            daysForward++;
        }

        if (daysForward >= MAX_FORWARD) {
            LOG.warn("Could not find trading day within {} days after {}, using original date",
                MAX_FORWARD, date);
            return date;
        }

        if (daysForward > 0) {
            LOG.debug("Adjusted {} to next trading day: {} ({} days forward)",
                date, adjusted, daysForward);
        }

        return adjusted;
    }
}
