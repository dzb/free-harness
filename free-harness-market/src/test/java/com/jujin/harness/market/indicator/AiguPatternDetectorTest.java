package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 高频形态检测: 头肩底/黄金坑/多头突出部/加速见顶底。 */
class AiguPatternDetectorTest {

    private static final LocalDate D0 = LocalDate.of(2024, 1, 1);

    private record B(double o, double h, double l, double c, long v) {}

    private static List<KLineBar> toBars(List<B> bs) {
        var out = new ArrayList<KLineBar>();
        int i = 0;
        for (var b : bs) {
            LocalDate d = D0.plusDays(++i);
            double O = b.o, H = b.h, L = b.l, C = b.c;
            long V = b.v;
            out.add(new KLineBar() {
                @Override public LocalDate date() { return d; }
                @Override public BigDecimal open() { return BigDecimal.valueOf(O); }
                @Override public BigDecimal high() { return BigDecimal.valueOf(H); }
                @Override public BigDecimal low() { return BigDecimal.valueOf(L); }
                @Override public BigDecimal close() { return BigDecimal.valueOf(C); }
                @Override public long volume() { return V; }
            });
        }
        return out;
    }

    /** 横盘基线: 价格10, 量1000。 */
    private static void flat(List<B> bs, int days) {
        for (int i = 0; i < days; i++) bs.add(new B(10, 10.1, 9.9, 10, 1000));
    }

    @Test
    void goldenPitDetectedOnRecovery() {
        var bs = new ArrayList<B>();
        // 健康横盘后温和上行到11 (bias60 > -3%)
        for (int i = 0; i < 60; i++) {
            double p = 10 + i * 0.015;   // 缓涨至 ~10.9
            bs.add(new B(p, p + 0.1, p - 0.1, p + 0.02, 1000));
        }
        // 挖坑: 5天内从11跌到9.5 (-13.6%), 坑底放量恐慌
        bs.add(new B(11, 11.1, 10.4, 10.5, 1500));
        bs.add(new B(10.5, 10.5, 9.8, 9.9, 2500));
        bs.add(new B(9.9, 9.9, 9.4, 9.6, 3200));   // 坑底
        bs.add(new B(9.6, 9.8, 9.5, 9.7, 1800));
        bs.add(new B(9.7, 10.2, 9.6, 10.1, 2000));
        // 收复过半 (≥ 9.4 + 0.5*(11.1-9.4)=10.25)
        bs.add(new B(10.1, 10.6, 10.0, 10.5, 1600));
        assertTrue(AiguSignalDetector.goldenPit(toBars(bs)), "黄金坑收复应触发");
    }

    @Test
    void bullProtrusionOnTightBoxBreakout() {
        var bs = new ArrayList<B>();
        // 窄箱: 20日 10±0.3 (~6%宽), 量能萎缩
        for (int i = 0; i < 40; i++) {
            boolean shrink = i >= 20;
            bs.add(new B(10, 10.15, 9.85, 10, shrink ? 600 : 1000));
        }
        // 放量突出箱顶
        bs.add(new B(10.05, 10.8, 10.0, 10.65, 2600));
        assertTrue(AiguSignalDetector.bullProtrusion(toBars(bs)), "窄箱缩量+放量突出应触发");
    }

    @Test
    void wideHeavyBoxIsNotProtrusionButCongestion() {
        var bs = new ArrayList<B>();
        // 宽箱 12%+: R1 领地
        for (int i = 0; i < 40; i++) {
            boolean up = i % 2 == 0;
            bs.add(new B(up ? 10 : 11.2, up ? 11.3 : 11.2, up ? 10 : 10.1,
                up ? 11.1 : 10.1, 1500));
        }
        assertFalse(AiguSignalDetector.bullProtrusion(toBars(bs)));
    }

    @Test
    void accelerationTopAtHighWithSurge() {
        var bs = new ArrayList<B>();
        // 前30日缓涨 10→11 (retPrior≈+5%)
        for (int i = 0; i < 30; i++) {
            double p = 10 + i * 0.033;
            bs.add(new B(p, p + 0.1, p - 0.1, p + 0.03, 1000));
        }
        // 近10日加速 12→14 (+16%), 放量
        for (int i = 0; i < 10; i++) {
            double p = 12 + i * 0.22;
            bs.add(new B(p, p + 0.25, p - 0.05, p + 0.2, 2200));
        }
        assertEquals(AiguSignalDetector.Exhaustion.TOP,
            AiguSignalDetector.acceleration(toBars(bs)));
    }

    @Test
    void accelerationBottomAtLowWithClimaxVolume() {
        var bs = new ArrayList<B>();
        // 前30日缓跌 14→13.5 (retPrior≈-3%)
        for (int i = 0; i < 30; i++) {
            double p = 14 - i * 0.016;
            bs.add(new B(p, p + 0.1, p - 0.1, p - 0.01, 1000));
        }
        // 近10日加速下跌 12→9.5 (-21%), 尾部放量高潮
        for (int i = 0; i < 10; i++) {
            double p = 12 - i * 0.27;
            long v = i >= 6 ? 2400 : 1100;
            bs.add(new B(p, p + 0.08, p - 0.28, p - 0.22, v));
        }
        assertEquals(AiguSignalDetector.Exhaustion.BOTTOM,
            AiguSignalDetector.acceleration(toBars(bs)));
    }

    private static void assertFalse(boolean cond) { org.junit.jupiter.api.Assertions.assertFalse(cond); }
}
