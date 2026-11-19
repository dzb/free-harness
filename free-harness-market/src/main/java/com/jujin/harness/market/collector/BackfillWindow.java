package com.jujin.harness.market.collector;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 倒序深补的窗口切分（纯逻辑，可测）。
 *
 * <p>数据源单段上限 640 根（{@code TencentKLineClient.PAGE_SIZE}），按<b>交易日历</b>
 * 折算自然日边界：窗口 {@code [from, to]} 含 ≤ {@code barsPerWindow} 个交易日。
 * 从近到远切到 {@code since}，相邻窗口无缝无叠：{@code next.to == prev.from - 1}。
 *
 * <p>为什么必须从近到远：一只股票只有当前窗口完成（成功，或确认「源端无此段」）才允许
 * 进入更老窗口——数据连续性优先，宁可停在新的边界，也不跳过去补更老的段。
 *
 * <p>日历不可用（离线/未同步）时按 5/7 折算自然日兜底，宁可窗口偏大也不错切。
 */
public final class BackfillWindow {

    /** 单窗覆盖的日期闭区间。 */
    public record Window(LocalDate from, LocalDate to) {
        public boolean contains(LocalDate date) {
            return date != null && !date.isBefore(from) && !date.isAfter(to);
        }

        @Override public String toString() { return "[" + from + "," + to + "]"; }
    }

    /** 防御上限：20 年 × 每年 ~250 交易日 / 640 ≈ 8 窗，这里给足余量。 */
    private static final int MAX_WINDOWS = 64;

    private BackfillWindow() {}

    /**
     * 从 {@code today} 往回切到 {@code since}（含两端），返回<b>近 → 远</b>有序窗口。
     * {@code since} 不早于 {@code today} 时返回空列表（无需深补）。
     */
    public static List<Window> split(LocalDate since, LocalDate today, int barsPerWindow,
                                     Predicate<LocalDate> isTradingDay) {
        if (since == null || today == null || !since.isBefore(today)) return List.of();
        int bars = Math.max(1, barsPerWindow);
        Predicate<LocalDate> trading = isTradingDay != null ? isTradingDay : d -> true;

        var windows = new ArrayList<Window>();
        LocalDate to = today;
        while (!to.isBefore(since) && windows.size() < MAX_WINDOWS) {
            LocalDate from = walkBack(to, bars, trading);
            if (from.isBefore(since)) from = since;
            if (!from.isBefore(to)) from = to;   // 防御：单日窗口也必须前进
            windows.add(new Window(from, to));
            if (!from.isAfter(since)) break;
            to = from.minusDays(1);
        }
        return windows;
    }

    /**
     * 从 {@code to} 往回数第 {@code bars} 个交易日（含 to 当天）。
     * 日历走不满（区间不够长或日历缺失）时按 5/7 折算自然日兜底。
     */
    private static LocalDate walkBack(LocalDate to, int bars, Predicate<LocalDate> trading) {
        int seen = 0;
        LocalDate d = to;
        int guard = bars * 4 + 64;   // 交易日密度最低也有 ~1/4，再留余量
        while (guard-- > 0) {
            if (trading.test(d)) {
                seen++;
                if (seen >= bars) return d;
            }
            d = d.minusDays(1);
        }
        return to.minusDays((long) Math.ceil(bars * 7.0 / 5.0));
    }
}
