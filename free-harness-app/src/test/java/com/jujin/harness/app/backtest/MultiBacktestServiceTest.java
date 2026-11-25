package com.jujin.harness.app.backtest;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 多策略日期并集：评分刷新间隔含首尾 → 步进 interval-1。 */
class MultiBacktestServiceTest {

    private static List<LocalDate> days(int n) {
        var out = new ArrayList<LocalDate>();
        LocalDate d = LocalDate.of(2025, 1, 2);
        for (int i = 0; i < n; i++) out.add(d.plusDays(i));
        return out;
    }

    @Test
    void unionUsesInclusiveTradingDayCounting() {
        var d = days(20);
        var union = MultiBacktestService.unionScoringDates(d, Map.of(
            "momentum", 5,   // 0,4,8,12,16
            "value", 20));   // 0,19
        assertEquals(List.of(d.get(0), d.get(4), d.get(8), d.get(12), d.get(16), d.get(19)),
            union);
    }

    @Test
    void intervalOneMeansEveryDay() {
        var d = days(5);
        assertEquals(d, MultiBacktestService.unionScoringDates(d, Map.of("x", 1)));
    }

    @Test
    void unionDeduplicatesSharedDates() {
        var d = days(10);
        var union = MultiBacktestService.unionScoringDates(d, Map.of(
            "a", 5, "b", 5));
        assertEquals(List.of(d.get(0), d.get(4), d.get(8)), union);
    }
}
