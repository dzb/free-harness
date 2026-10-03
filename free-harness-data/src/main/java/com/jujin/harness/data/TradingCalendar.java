package com.jujin.harness.data;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Trading calendar — adjusts dates to last trading day.
 *
 * <p>Handles weekends and common holidays for CN/US/HK markets.
 * For CN market, holidays are statically defined (major holidays only),
 * plus a runtime overlay synced from the official A-share trading calendar
 * (同花顺 hithink) via {@link #syncCnTradingDays}.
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
        LocalDate.of(2026, 9, 25),  // 中秋（周五，9-25..9-27 休市，9-28 开市）
        LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 3), // 国庆
        LocalDate.of(2026, 10, 4), LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 6),
        LocalDate.of(2026, 10, 7),  // 国庆（周三，10-1..10-7 休市，10-8 开市）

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

    // CN runtime overlay — 官方交易日历同步结果（hithink trading-days，窗口近一年）。
    // 静态表覆盖 2022-2027；官方列表在窗口内全权：列表中的日期一律为交易日（含周末补班），
    // 列表外的工作日一律为休市日。两集合互斥，由 syncCnTradingDays 维护。
    private static final Set<LocalDate> CN_SYNCED_TRADING_DAYS = ConcurrentHashMap.newKeySet();
    private static final Set<LocalDate> CN_SYNCED_HOLIDAYS = ConcurrentHashMap.newKeySet();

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
     * 用官方交易日序列同步 CN 覆盖层。
     *
     * <p>窗口 {@code [from, to]} 内按官方列表全权覆盖：
     * 列表中的日期记为交易日（含周末补班日，纠正静态表的周末恒休假设），
     * 列表外的工作日记为休市日（覆盖静态表未列出的节假日/临时休市）。
     * 静态表在窗口外继续兜底。幂等；失败由调用方决定是否告警。
     *
     * @param tradingDays 官方交易日序列（升序）
     * @param from        窗口起点（含）
     * @param to          窗口终点（含）
     * @return 本次新增/变更的覆盖条目数
     */
    public static int syncCnTradingDays(Collection<LocalDate> tradingDays,
                                        LocalDate from, LocalDate to) {
        if (tradingDays == null || tradingDays.isEmpty()
                || from == null || to == null || from.isAfter(to)) return 0;
        var official = new java.util.TreeSet<LocalDate>(tradingDays);
        // 结构性防御(2026-09 自审): "窗口内非官方日=休市"只对官方数据覆盖区间成立。
        // 上游 API 通常只返回过去 N 年 — 若调用方把 to 递到未来, 窗口内每一个未来工作日
        // 都会被误标休市(曾一次性污染 ~250 天, 采集/新鲜度锚全部漂走)。钳到覆盖区内。
        LocalDate first = official.first(), last = official.last();
        if (from.isBefore(first)) from = first;
        if (to.isAfter(last)) to = last;
        if (from.isAfter(to)) return 0;
        Set<LocalDate> officialSet = Set.copyOf(official);
        int added = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (officialSet.contains(d)) {
                CN_SYNCED_TRADING_DAYS.add(d);
                if (CN_SYNCED_HOLIDAYS.remove(d)) added++;
            } else {
                DayOfWeek dow = d.getDayOfWeek();
                if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) continue;
                if (CN_SYNCED_HOLIDAYS.add(d)) added++;
            }
        }
        if (added > 0) {
            LOG.info("TradingCalendar: synced CN overlay from official calendar ({}..{}): {} changes",
                from, to, added);
        }
        return added;
    }

    /**
     * 全量替换 CN 官方覆盖层后再应用新窗口（审计 3.5：旧实现只进不出 —
     * 常驻进程跨周后旧窗口把某工作日误标休市将永久生效，且"未来交易日"只剩静态表兜底）。
     * 清空到重放之间读者短暂看到静态表口径（分钟级、仅 09:00 前后），可接受。
     */
    public static int replaceCnOverlay(java.util.Collection<LocalDate> tradingDays,
                                       LocalDate from, LocalDate to) {
        CN_SYNCED_TRADING_DAYS.clear();
        CN_SYNCED_HOLIDAYS.clear();
        return syncCnTradingDays(tradingDays, from, to);
    }

    /** 官方日历同步出的 CN 额外休市日数量（观测/测试用）。 */
    public static int syncedHolidayCount() {
        return CN_SYNCED_HOLIDAYS.size();
    }

    /** 官方日历同步出的 CN 交易日数量（含补班，观测/测试用）。 */
    public static int syncedTradingDayCount() {
        return CN_SYNCED_TRADING_DAYS.size();
    }

    /**
     * Check if the given date is a trading day.
     * @return true if the date is a trading day (non-weekend, non-holiday,
     *         or an official makeup workday on a synced weekend)
     */
    public static boolean isTradingDay(LocalDate date, Market market) {
        if (date == null) return false;

        DayOfWeek dow = date.getDayOfWeek();

        // 官方日历窗口内全权：明确为交易日的日期（含周末补班）直接判定为交易日
        if (market == Market.CN && CN_SYNCED_TRADING_DAYS.contains(date)) {
            return true;
        }

        // Weekend check
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
            return false;
        }

        // Holiday check
        return switch (market) {
            case CN -> !CN_HOLIDAYS.contains(date) && !CN_SYNCED_HOLIDAYS.contains(date);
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
