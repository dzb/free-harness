package com.jujin.harness.strategy.adapter;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 预热日期必须与 evaluate 的“含首尾”刷新口径一致。 */
class ScoringWarmDatesTest {

    private static List<LocalDate> tradingDays(LocalDate start, LocalDate end) {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
        }
        return out;
    }

    @Test
    void intervalFiveWarmsEveryFourthTradingDay() {
        LocalDate start = LocalDate.of(2024, 1, 2);
        LocalDate end = LocalDate.of(2024, 2, 29);
        var days = tradingDays(start, end);
        var warmed = ScoringSignalProvider.warmDates(start, end, 5);

        assertEquals(0, days.indexOf(warmed.get(0)), "首日必须预热");
        for (int i = 1; i < warmed.size(); i++) {
            int prev = days.indexOf(warmed.get(i - 1));
            int current = days.indexOf(warmed.get(i));
            assertEquals(4, current - prev,
                "tradingDaysBetween 含首尾：interval=5 时下一次刷新应在 index+4");
        }
    }

    @Test
    void intervalOneWarmsEveryTradingDay() {
        LocalDate start = LocalDate.of(2024, 1, 2);
        LocalDate end = LocalDate.of(2024, 1, 12);
        assertEquals(tradingDays(start, end),
            ScoringSignalProvider.warmDates(start, end, 1));
    }
}
