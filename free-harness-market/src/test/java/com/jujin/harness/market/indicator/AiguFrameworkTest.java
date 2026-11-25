package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.indicator.AiguSignal.AiguRule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 艾古框架：基元 / 规则 / 与旧实现等价性。
 *
 * <p>等价性用例是重构的安全网：{@code AiguSignalDetector.detect} 现在委托框架，
 * 同一批随机K线上框架（calibrated）必须与旧静态方法逐字段一致。
 */
class AiguFrameworkTest {

    private static final LocalDate D0 = LocalDate.of(2024, 1, 1);

    private record B(double o, double h, double l, double c, long v) {}

    private static List<KLineBar> toBars(List<B> bs) {
        var out = new ArrayList<KLineBar>();
        int i = 0;
        for (var b : bs) {
            LocalDate d = D0.plusDays(++i);
            out.add(bar(d, b.o, b.h, b.l, b.c, b.v));
        }
        return out;
    }

    private static KLineBar bar(LocalDate d, double o, double h, double l, double c, long v) {
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return BigDecimal.valueOf(o); }
            @Override public BigDecimal high() { return BigDecimal.valueOf(h); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(l); }
            @Override public BigDecimal close() { return BigDecimal.valueOf(c); }
            @Override public long volume() { return v; }
        };
    }

    private static void flat(List<B> bs, int days, double p, long v) {
        for (int i = 0; i < days; i++) bs.add(new B(p, p + 0.1, p - 0.1, p, v));
    }

    // ── 基元 ──

    @Test
    void costHandlesLotAndShareVolumeWithAmount() {
        // 实库 600519/000001 的 amount/volume = 价格×100（volume=手），
        // 而 688981 是价格×1（volume=股）。两种口径都必须算出同一个 P。
        var lots = new ArrayList<KLineBar>();
        var shares = new ArrayList<KLineBar>();
        for (int i = 0; i < 120; i++) {
            double p = 10 + i * 0.05;
            long vol = 1000;
            LocalDate d = D0.plusDays(i + 1);
            lots.add(barAmount(d, p, p + 0.05, p - 0.05, p, vol, p * vol * 100));
            shares.add(barAmount(d, p, p + 0.05, p - 0.05, p, vol, p * vol));
        }
        double pLots = AiguPrimitives.profitRatio(lots, 119, 120, 40);
        double pShares = AiguPrimitives.profitRatio(shares, 119, 120, 40);
        assertTrue(pLots > 0.95, "手口径 P 应接近 1，实际 " + pLots);
        assertEquals(pLots, pShares, 1e-6, "两种量单位应得到同一个 P");
        assertTrue(AiguPrimitives.overheadRatio(lots, 119, 250) < 0.05,
            "单边上涨不应有上方套牢盘");
    }

    private static KLineBar barAmount(LocalDate d, double o, double h, double l,
                                      double c, long v, double amount) {
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return BigDecimal.valueOf(o); }
            @Override public BigDecimal high() { return BigDecimal.valueOf(h); }
            @Override public BigDecimal low() { return BigDecimal.valueOf(l); }
            @Override public BigDecimal close() { return BigDecimal.valueOf(c); }
            @Override public long volume() { return v; }
            @Override public BigDecimal amount() { return BigDecimal.valueOf(amount); }
        };
    }

    @Test
    void profitRatioNearOneWhenEveryoneProfits() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 120; i++) {
            double p = 10 + i * 0.05;   // 单边上涨
            bs.add(new B(p, p + 0.05, p - 0.05, p, 1000));
        }
        double p = AiguPrimitives.profitRatio(toBars(bs), 119, 120, 40);
        assertTrue(p > 0.95, "单边上涨时获利盘应接近 1，实际 " + p);
    }

    @Test
    void profitRatioNearZeroWhenEveryoneLoses() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 120; i++) {
            double p = 20 - i * 0.08;   // 单边下跌
            bs.add(new B(p, p + 0.05, p - 0.05, p, 1000));
        }
        double p = AiguPrimitives.profitRatio(toBars(bs), 119, 120, 40);
        assertTrue(p < 0.10, "单边下跌时获利盘应接近 0，实际 " + p);
    }

    @Test
    void waveCountFindClearThreeWaveDown() {
        var bs = new ArrayList<B>();
        flat(bs, 20, 20, 1000);
        addLeg(bs, 20.0, 18.0, 8, 1200);   // 第一浪
        addLeg(bs, 18.0, 19.0, 5, 900);    // 反弹
        addLeg(bs, 19.0, 17.0, 8, 800);    // 第二浪
        addLeg(bs, 17.0, 17.8, 5, 700);    // 反弹
        addLeg(bs, 17.8, 16.5, 9, 600);    // 第三浪
        var w = AiguPrimitives.waveCount(toBars(bs), bs.size() - 1, 120, 0.05);
        assertTrue(w.clear(), "摆动应清晰: " + w.note());
        assertTrue(w.threeWaveDown(), "应识别三浪下跌，legs=" + w.legs());
    }

    private static void addLeg(List<B> bs, double from, double to, int days, long vol) {
        for (int i = 1; i <= days; i++) {
            double p = from + (to - from) * i / days;
            double hi = Math.max(p, p + 0.05);
            double lo = Math.min(p, p - 0.05);
            bs.add(new B(p, hi, lo, p, vol));
        }
    }

    @Test
    void pressureMapSeesOverheadSupply() {
        var bs = new ArrayList<B>();
        // 大量成交堆积在 20~21，现价 19 → 上方全是套牢盘
        for (int i = 0; i < 220; i++) {
            bs.add(new B(20.4, 20.6, 20.2, 20.4, 5000));
        }
        for (int i = 0; i < 10; i++) {
            bs.add(new B(19.0, 19.2, 18.8, 19.0, 1000));
        }
        var pr = AiguPrimitives.pressure(toBars(bs), bs.size() - 1, 250);
        assertTrue(pr.valid());
        assertTrue(pr.overheadRatio() > 0.8, "上方筹码应占多数，实际 " + pr.overheadRatio());
    }

    // ── 规则 ──

    @Test
    void r2TriggersOnVolumeEngulf() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 70; i++) {
            double p = 14.5 - i * 0.05;   // 明确的下跌趋势（10日前价高于现价）
            bs.add(new B(p, p + 0.1, p - 0.1, p, 1000));
        }
        // 前阴
        bs.add(new B(10.5, 10.6, 10.2, 10.3, 1000));
        // 放量长阳反包前阴开盘
        bs.add(new B(10.3, 11.25, 10.2, 11.2, 3000));
        var bars = toBars(bs);
        var cal = new AiguFramework(AiguConfig.calibrated()).evaluate(bars);
        assertTrue(cal.hasRule(AiguRule.R2_BULL_REVERSAL), "应触发 R2: " + cal.summary());
        // 旧口径的已知缺陷：逆击日当天的巨量把 5/60 量比推过 1.2，R1 反而否决 R2
        assertFalse(cal.triggered(), "校准基线应复现旧的自否决行为: " + cal.summary());

        var fw = new AiguFramework(AiguConfig.framework()).evaluate(bars);
        assertTrue(fw.triggered(), "定稿结构下不应自我否决: " + fw.summary());
        assertTrue(fw.confidence() > 0);
    }

    @Test
    void r1VetoesWideHeavyBox() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 55; i++) {
            boolean up = i % 2 == 0;
            bs.add(new B(up ? 10 : 11.2, up ? 11.3 : 11.2, up ? 10 : 10.1,
                up ? 11.1 : 10.1, 1000));
        }
        for (int i = 0; i < 5; i++) {
            bs.add(new B(10.2, 11.0, 10.1, 10.6, 3000));   // 近5日放量滞涨
        }
        var a = new AiguFramework(AiguConfig.calibrated()).evaluate(toBars(bs));
        assertTrue(a.hasVeto(AiguRule.R1_BEARISH_CONGESTION), "宽箱放量滞涨应否决: " + a.summary());
        assertFalse(a.triggered());
    }

    @Test
    void theoryConfigRejectsWeakerR2() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 70; i++) {
            double p = 14.5 - i * 0.05;
            bs.add(new B(p, p + 0.1, p - 0.1, p, 1000));
        }
        bs.add(new B(10.5, 10.6, 10.2, 10.3, 1000));
        // 实体 0.65、量比 1.8：校准版通过，原文版（0.7/2.0）不通过
        bs.add(new B(10.3, 11.2, 10.2, 11.15, 1800));
        var bars = toBars(bs);
        var cal = new AiguFramework(AiguConfig.calibrated()).evaluate(bars);
        var theory = new AiguFramework(AiguConfig.theory()).evaluate(bars);
        assertTrue(cal.hasRule(AiguRule.R2_BULL_REVERSAL));
        assertFalse(theory.hasRule(AiguRule.R2_BULL_REVERSAL));
    }

    /** 上方 2% 处有密集套牢区 + 弱放量逆击（抛压相关测试共用）。 */
    private static List<B> overheadSetupBars() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 200; i++) {
            bs.add(new B(20.4, 20.6, 20.2, 20.4, 5000));
        }
        // 快速回落：10 日前还在 20.4，上方 2% 就是密集套牢区
        for (int i = 0; i < 5; i++) {
            double p = 20.4 - i * 0.28;
            bs.add(new B(p, p + 0.1, p - 0.2, p - 0.05, 1200));
        }
        // 给一个触发（放量长阳反包），但放量强度不足以吃掉上方套牢盘
        bs.add(new B(19.1, 19.4, 18.9, 19.0, 1000));
        bs.add(new B(18.9, 20.1, 18.8, 20.0, 8000));
        return bs;
    }

    @Test
    void overheadPressureVetoesEntry() {
        var a = new AiguFramework(AiguConfig.framework())
            .evaluate(toBars(overheadSetupBars()));
        assertTrue(a.hasVeto(AiguRule.OVERHEAD_PRESSURE), "上方近处 HVN 应否决: " + a.summary());
    }

    @Test
    void exitSignalOnlyWhenConfigured() {
        var bs = new ArrayList<B>();
        for (int i = 0; i < 55; i++) {
            boolean up = i % 2 == 0;
            bs.add(new B(up ? 10 : 11.2, up ? 11.3 : 11.2, up ? 10 : 10.1,
                up ? 11.1 : 10.1, 1000));
        }
        for (int i = 0; i < 5; i++) bs.add(new B(10.2, 11.0, 10.1, 10.6, 3000));
        var bars = toBars(bs);
        assertTrue(new AiguFramework(AiguConfig.framework()).evaluate(bars)
            .hasVeto(AiguRule.R1_BEARISH_CONGESTION), "R1 仍应识别");
        assertFalse(new AiguFramework(AiguConfig.framework()).evaluate(bars).exitSignal(),
            "默认不定稿否决离场（实测劣于基线）");
        var exitCfg = new AiguConfig(AiguConfig.Primitives.defaults(), AiguConfig.Rules.framework(),
            new AiguConfig.Filters(60, true, true, true, true, 0.05, 0.03,
                true, false, true, false, false, false), java.util.Set.of());
        assertTrue(new AiguFramework(exitCfg).evaluate(bars).exitSignal(),
            "打开 exitOnVeto 后命中否决应给出离场信号");
    }

    /** Phase 1 消融：framework-shortmirror 只加空头镜像否决，其余保持校准。 */
    @Test
    void shortMirrorOnlyAblationLeavesOtherFiltersCalibrated() {
        var cfg = AiguConfig.byMode("framework-shortmirror");
        assertTrue(cfg.filters().shortMirror(), "镜像必须开启");
        assertFalse(cfg.filters().exitOnShort(), "不能砍持仓（与 framework-shortexit 的区别）");
        assertFalse(cfg.filters().exitOnVeto());
        assertFalse(cfg.filters().accelTopVeto(), "黄牌不参与本消融");
        assertFalse(cfg.filters().overheadVeto(), "抛压不参与本消融");
        assertTrue(cfg.filters().distributionVeto());
        assertTrue(cfg.filters().bearishStrikeVeto());
        assertTrue(cfg.triggerEnabled(AiguRule.R2_BULL_REVERSAL));
        assertFalse(cfg.triggerEnabled(AiguRule.R3_SHAKEOUT_DONE));
        assertFalse(cfg.triggerEnabled(AiguRule.R6_IPO_PATTERN));
        assertFalse(cfg.triggerEnabled(AiguRule.R7_STRONG_BULL));
    }

    /** Phase 1 消融：framework-caution 只出黄牌，不硬否决。 */
    @Test
    void cautionOnlyAblationNeverVetoesRisk() {
        var cfg = AiguConfig.byMode("framework-caution");
        assertTrue(cfg.filters().cautionOnly());
        assertFalse(cfg.filters().overheadVeto());
        assertFalse(cfg.filters().accelTopVeto());
        assertFalse(cfg.filters().shortMirror());
        assertFalse(cfg.filters().exitOnVeto());
        assertFalse(cfg.filters().exitOnShort());
        assertTrue(cfg.filters().distributionVeto());
        assertTrue(cfg.filters().bearishStrikeVeto());

        // 与 overheadPressureVetoesEntry 同一组 K 线：framework 模式硬否决，黄牌模式只记风险
        var bars = toBars(overheadSetupBars());

        assertTrue(new AiguFramework(AiguConfig.framework()).evaluate(bars)
            .hasVeto(AiguRule.OVERHEAD_PRESSURE), "framework 模式仍应硬否决");
        var caution = new AiguFramework(cfg).evaluate(bars);
        assertFalse(caution.hasVeto(AiguRule.OVERHEAD_PRESSURE), "黄牌-only 不允许硬否决");
        assertTrue(caution.cautions().stream()
            .anyMatch(s -> s.rule() == AiguRule.OVERHEAD_PRESSURE), "应记入黄牌");
    }

    /** Phase 2 弱市档：上方抛压仅作黄牌，不否决、不评估其他风险。 */
    @Test
    void overheadCautionPresetOnlyCautionsOverhead() {
        var cfg = AiguConfig.overheadCaution();
        assertTrue(cfg.filters().overheadCautionOnly());
        assertFalse(cfg.filters().cautionOnly());
        assertFalse(cfg.filters().overheadVeto());
        assertFalse(cfg.filters().accelTopVeto());
        assertFalse(cfg.filters().shortMirror());
        assertFalse(cfg.filters().exitOnVeto());
        assertFalse(cfg.filters().exitOnShort());
        assertTrue(cfg.filters().distributionVeto());
        assertTrue(cfg.filters().bearishStrikeVeto());

        var a = new AiguFramework(cfg).evaluate(toBars(overheadSetupBars()));
        assertFalse(a.hasVeto(AiguRule.OVERHEAD_PRESSURE), "弱市档不允许抛压硬否决");
        assertTrue(a.cautions().stream()
            .anyMatch(s -> s.rule() == AiguRule.OVERHEAD_PRESSURE), "抛压应记入黄牌");
    }

    /** Phase 1 消融：framework-overhead 只开上方抛压，其余风险过滤保持关闭。 */
    @Test
    void overheadOnlyAblationKeepsOtherRiskFiltersOff() {
        var cfg = AiguConfig.byMode("framework-overhead");
        assertTrue(cfg.filters().overheadVeto());
        assertFalse(cfg.filters().cautionOnly());
        assertFalse(cfg.filters().accelTopVeto());
        assertFalse(cfg.filters().shortMirror());
        assertFalse(cfg.filters().exitOnVeto());
        assertFalse(cfg.filters().exitOnShort());
        assertTrue(cfg.filters().distributionVeto());
        assertTrue(cfg.filters().bearishStrikeVeto());

        // 弱触发（置信度 <45）下抛压照旧硬否决
        var a = new AiguFramework(cfg).evaluate(toBars(overheadSetupBars()));
        assertTrue(a.hasVeto(AiguRule.OVERHEAD_PRESSURE), "弱触发下抛压应硬否决: " + a.summary());
    }

    // ── 与旧实现逐字段等价（重构安全网）──

    @Test
    void calibratedFrameworkMatchesLegacyDetector() {
        for (int seed = 0; seed < 300; seed++) {
            var bars = randomBars(seed);
            int n = bars.size();
            var s = AiguSignalDetector.detect(bars);

            boolean r2 = AiguSignalDetector.bullReversal(bars, n - 1);
            boolean r4 = !r2 && AiguSignalDetector.doubleBottom(bars);
            boolean r8 = !r2 && !r4 && AiguSignalDetector.healthyExhaust(bars);
            boolean r1 = AiguSignalDetector.bearishCongestion(bars);
            boolean strike = AiguSignalDetector.bearishStrike(bars);
            boolean trap = DistributionDayDetector.isDistributionDay(bars);

            assertEquals(r2, s.bullReversal(), "R2 seed=" + seed);
            assertEquals(r4, s.doubleBottom(), "R4 seed=" + seed);
            assertEquals(r8, s.healthyExhaust(), "R8 seed=" + seed);
            assertEquals(r1, s.bearishCongestion(), "R1 seed=" + seed);
            assertEquals(strike, s.bearishStrike(), "空头逆击 seed=" + seed);
            assertEquals(trap, s.trapDay(), "出货日 seed=" + seed);

            assertEquals(r2 ? AiguSignalDetector.bullReversalConfidence(bars, n - 1) : 0,
                s.r2Confidence(), 1e-9, "R2 置信度 seed=" + seed);
            assertEquals(r4 ? AiguSignalDetector.doubleBottomConfidence(bars) : 0,
                s.r4Confidence(), 1e-9, "R4 置信度 seed=" + seed);
            assertEquals(r8 ? AiguSignalDetector.healthyExhaustConfidence(bars) : 0,
                s.r8Confidence(), 1e-9, "R8 置信度 seed=" + seed);
        }
    }

    private static List<KLineBar> randomBars(int seed) {
        var rnd = new Random(seed);
        var bs = new ArrayList<B>();
        double price = 10 + rnd.nextDouble() * 10;
        for (int i = 0; i < 180; i++) {
            double drift = (rnd.nextDouble() - 0.48) * 0.06;
            double open = Math.max(1, price);
            double close = Math.max(1, open * (1 + drift));
            double high = Math.max(open, close) * (1 + rnd.nextDouble() * 0.02);
            double low = Math.min(open, close) * (1 - rnd.nextDouble() * 0.02);
            long vol = (long) (500 + rnd.nextDouble() * 2500);
            bs.add(new B(open, high, low, close, vol));
            price = close;
        }
        return toBars(bs);
    }
}
