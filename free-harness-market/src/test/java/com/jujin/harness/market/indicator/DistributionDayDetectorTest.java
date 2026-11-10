package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DistributionDayDetectorTest {

    private static final LocalDate D0 = LocalDate.of(2025, 1, 1);

    /** 合成K线: 均量1000的横盘, 最后一天可定制。 */
    private static List<KLineBar> bars(double lastOpen, double lastHigh, double lastLow,
                                        double lastClose, long lastVolume) {
        var list = new ArrayList<KLineBar>();
        for (int i = 0; i < 40; i++) {
            int d = i + 1;
            list.add(bar(D0.plusDays(d), 10, 10.2, 9.8, 10, 1000));
        }
        list.add(bar(D0.plusDays(41), lastOpen, lastHigh, lastLow, lastClose, lastVolume));
        return list;
    }

    private static KLineBar bar(LocalDate date, double o, double h, double l, double c, long v) {
        return new KLineBar() {
            @Override public LocalDate date() { return date; }
            @Override public BigDecimal open() { return BigDecimal.valueOf(o); }
            @Override public BigDecimal high() { return BigDecimal.valueOf(h); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(l); }
            @Override public BigDecimal close() { return BigDecimal.valueOf(c); }
            @Override public long volume() { return v; }
        };
    }

    @Test
    void longUpperShadowWithWeakCloseAndVolumeIsDistribution() {
        // 冲11.8收10.1: 上影(11.8-10.1)/2=0.85>0.6, 收盘位(10.1-10)/1.8=0.06<0.3, 放量5x
        assertTrue(DistributionDayDetector.isDistributionDay(bars(10, 11.8, 10, 10.1, 5000)));
    }

    @Test
    void falseBreakoutIsDistribution() {
        // 前39根最高10.2; 盘中冲10.4新高但收盘10.05未站上, 放量 → 假突破
        // 上影=(10.4-10.05)/0.7=0.5<0.6 不触发指纹1, 仅指纹2
        assertTrue(DistributionDayDetector.isDistributionDay(bars(10, 10.4, 9.7, 10.05, 3000)));
    }

    @Test
    void benignPullbackWithoutVolumePasses() {
        // 同样的上影+收低, 但缩量 → 豁免(超买区良性回吐)
        assertFalse(DistributionDayDetector.isDistributionDay(bars(10, 11.8, 10, 10.1, 800)));
    }

    @Test
    void longUpperShadowAloneWithoutWeakClosePasses() {
        // 上影长但收盘不低(收在振幅上半部) → 不否决
        assertFalse(DistributionDayDetector.isDistributionDay(bars(10, 11.8, 10, 11.5, 5000)));
    }

    @Test
    void flatBarCannotBeJudged() {
        // 一字板无振幅 → 不可判
        assertFalse(DistributionDayDetector.isDistributionDay(bars(10, 10, 10, 10, 5000)));
    }

    @Test
    void insufficientHistoryDefaultsToFalse() {
        assertFalse(DistributionDayDetector.isDistributionDay(List.of(
            bar(D0.plusDays(1), 10, 11.8, 10, 10.1, 5000))));
    }
}
