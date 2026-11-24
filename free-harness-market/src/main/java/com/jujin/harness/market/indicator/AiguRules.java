package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.indicator.AiguPrimitives.Box;
import com.jujin.harness.market.indicator.AiguPrimitives.WaveLeg;
import com.jujin.harness.market.indicator.AiguSignal.AiguRule;
import com.jujin.harness.market.indicator.AiguSignal.AiguSide;

import java.util.List;

/**
 * 艾古规则层 — R1-R8 + 空头镜像 + 否决，全部只读 {@link AiguContext}。
 *
 * <p>每个方法返回 {@code null} = 未命中；命中返回 0-100 置信度的
 * {@link AiguSignal}，detail 写清触发证据（复盘归因用）。
 *
 * <p>阈值全部来自 {@link AiguConfig.Rules}，不要在方法里写魔法数。
 */
public final class AiguRules {

    private AiguRules() {}

    // ═══════════════════════════════════════════════════════════
    // R1 震荡放量盘整 = 多头不利（否决）
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：低位/高位 + 振幅大 + 放量 + 滞涨（价格未突破区间）→ "突破即末路"。
     *
     * <p>量化：近 {@code r1Lookback} 日箱宽 &gt; 阈值；放量（校准版按 5/60 日均量，
     * 原文版要求近 3 根中至少 2 根量比达标）；收盘仍在箱体内且未有效突破箱顶。
     */
    public static AiguSignal r1(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        Box box = AiguPrimitives.box(bars, c.index(), r.r1Lookback());
        if (box == null || box.width() < r.r1BoxWidthMin()) return null;

        double vol5 = AiguPrimitives.avgVolume(bars, c.index() - 4, c.index());
        double vol60 = AiguPrimitives.avgVolume(bars, c.index() - 59, c.index());
        double ratio = vol60 > 0 ? vol5 / vol60 : 1;

        boolean volumeOk;
        if (r.r1RequireSustained()) {
            // "持续"只看**之前**三根：当天才放出来的量属于 R2/R4 的触发日，
            // 不能反过来被 R1 当成"震荡放量"否决（旧实现的自否决缺陷）。
            int hot = 0;
            for (int k = c.index() - 3; k <= c.index() - 1; k++) {
                if (k >= 0 && AiguPrimitives.volRatio(bars, k, 20) >= r.r1VolRatioMin()) hot++;
            }
            volumeOk = hot >= 2;
        } else {
            volumeOk = ratio > r.r1VolRatioMin();
        }
        if (!volumeOk) return null;
        double upperLimit = box.high() * 0.99;
        if (r.r1RequireSustained()) {
            // "滞涨"只在箱体中段成立：价格已经在箱体上沿附近时，
            // 放量上攻更可能是突破启动，不能拿 R1 把突破日砍掉。
            upperLimit = Math.min(upperLimit,
                box.low() + 0.75 * (box.high() - box.low()));
        }
        if (!(c.close() < upperLimit && c.close() > box.low())) return null;

        double conf = 50
            + Math.min(20, (box.width() - r.r1BoxWidthMin()) * 100)
            + Math.min(20, Math.max(0, ratio - 1) * 20);
        return new AiguSignal(AiguRule.R1_BEARISH_CONGESTION, AiguSide.BEAR,
            clamp(conf), c.index(),
            "箱宽 " + pct(box.width()) + " · 5/60量比 " + num(ratio)
                + " · 收盘未破箱顶 " + num(box.high()));
    }

    // ═══════════════════════════════════════════════════════════
    // R2 有效逆击 — 一票通过
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：下跌趋势中，放量长阳反包前阴。
     * 量化：前日阴线；当日实体/振幅 &gt; 阈值；量比 &gt; 阈值；
     * 收盘 ≥ 前阴开盘价；10 日前价位高于现价（下跌末端，不是高位反包）。
     */
    public static AiguSignal r2(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        if (!c.prevBear()) return null;
        if (c.bodyRatio() <= r.r2BodyMin()) return null;
        if (c.volRatio() < r.r2VolMin()) return null;
        if (c.index() < r.r2TrendLookback()) return null;
        double trendRef = bars.get(c.index() - r.r2TrendLookback()).close().doubleValue();
        if (trendRef <= c.close()) return null;
        double prevOpen = bars.get(c.index() - 1).open().doubleValue();
        if (c.close() < prevOpen) return null;

        double volPart = Math.min(40, (c.volRatio() - r.r2VolMin()) * 20);
        double bodyPart = Math.min(30, (c.bodyRatio() - r.r2BodyMin()) * 100);
        double engulfPart = Math.min(30, Math.max(0, (c.close() - prevOpen) / prevOpen * 100));
        double conf = clamp(volPart + bodyPart + engulfPart);
        return new AiguSignal(AiguRule.R2_BULL_REVERSAL, AiguSide.BULL, conf, c.index(),
            "放量 " + num(c.volRatio()) + "x · 实体 " + pct(c.bodyRatio())
                + " · 反包前阴开盘 " + num(prevOpen));
    }

    // ═══════════════════════════════════════════════════════════
    // R3 超买区空头回吐完成 = 必涨
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：强势股进入超买，缩量不跌/小涨；某日大幅低开高走中阳（常伴利空）
     * → 空头被迫回吐，多头尽歼 → 轻快上涨。
     */
    public static AiguSignal r3(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        boolean overboughtZone = c.rsi() >= r.r3OverboughtRsi() || c.pos52w() >= 0.70;
        if (!overboughtZone) return null;
        if (c.box() == null || c.box().width() > r.r3BoxWidthMax()) return null;
        if (c.volRatio5to20() >= 0.95) return null;      // 横盘中量能递减
        if (c.gapPct() > -r.r3GapMin()) return null;      // 必须明显低开
        if (c.bodyRatio() < 0.25) return null;            // 中阳，不是十字星
        if (c.close() < c.prevClose() * 0.99) return null; // 低开后收回失地
        if (c.volRatio() < r.r3VolMin()) return null;

        double conf = 40
            + Math.min(20, -c.gapPct() * 500)
            + Math.min(20, (c.close() - c.prevClose()) / c.prevClose() * 400 + 10)
            + Math.min(20, (c.volRatio() - r.r3VolMin()) * 20);
        return new AiguSignal(AiguRule.R3_SHAKEOUT_DONE, AiguSide.BULL, clamp(conf), c.index(),
            "超买区(" + num(c.rsi()) + ")低开 " + pct(c.gapPct())
                + " 收回 · 量比 " + num(c.volRatio()) + "x");
    }

    // ═══════════════════════════════════════════════════════════
    // R4 双底 / 头肩底
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：两个低点相近，右底放量突破颈线；左底时间跨度 &gt; 右底，左底量小。
     * 量化：近 60 日两低点差 &lt; 阈值、间隔 {@code [r4MinGap, r4MaxGap]}；
     * 底部在 120 日区间下沿 {@code r4DepthMax} 以内；当日放量且首次站上颈线。
     *
     * <p>{@code r4RequireSwingLows} 打开时，两个低点必须是 3 根窗口的摆动低点 —
     * 这是"只做清晰形态"的落地：随手取的两个低点不算双底。
     */
    public static AiguSignal r4(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        int last = c.index();
        if (last < 122) return null;
        if (c.volRatio() < r.r4VolMin()) return null;

        double rLo = Double.MAX_VALUE, rHi = 0;
        for (int k = last - 119; k <= last; k++) {
            rLo = Math.min(rLo, bars.get(k).low().doubleValue());
            rHi = Math.max(rHi, bars.get(k).high().doubleValue());
        }
        double band = rHi - rLo;
        if (band <= 0) return null;
        double close = c.close();

        for (int i2 = last - 4; i2 >= Math.max(last - r.r4MaxGap(), 12); i2--) {
            for (int i1 = i2 - r.r4MinGap(); i1 >= Math.max(last - 60, 2); i1--) {
                double l1 = bars.get(i1).low().doubleValue();
                double l2 = bars.get(i2).low().doubleValue();
                double diff = Math.abs(l1 - l2) / Math.min(l1, l2);
                if (diff > r.r4LowDiffMax()) continue;
                double depth = (Math.min(l1, l2) - rLo) / band;
                if (depth > r.r4DepthMax()) continue;
                // 左底必须是已确认的摆动低点；右底（i2）本身就在最近几根内，
                // 要求它"已确认"等于要求价格已经离开右底，会把正在进行中的突破全部排除。
                if (r.r4RequireSwingLows() && !isSwingLow(bars, i1, 3)) continue;

                double neck = 0;
                int neckIdx = i1;
                for (int k = i1; k <= i2; k++) {
                    double h = bars.get(k).high().doubleValue();
                    if (h > neck) { neck = h; neckIdx = k; }
                }
                if (close < neck * 1.01) continue;
                if (bars.get(last - 1).close().doubleValue() >= neck * 1.01) continue;

                if (r.r4RequireAsymmetry()) {
                    // 左底时间跨度 > 右底：左底之前的下跌段要比颈线到右底更长
                    int priorHigh = priorSwingHigh(bars, i1);
                    int leftSpan = priorHigh >= 0 ? i1 - priorHigh : 0;
                    int rightSpan = Math.max(0, i2 - neckIdx);
                    if (leftSpan <= rightSpan) continue;
                    // 左底量小、右底量能更强
                    if (AiguPrimitives.avgVolume(bars, i1 - 2, i1 + 2)
                        >= AiguPrimitives.avgVolume(bars, i2 - 2, i2 + 2)) continue;
                }

                double conf = 0;
                conf += Math.min(30, (c.volRatio() - r.r4VolMin()) * 15);
                conf += Math.min(40, (1 - depth) * 40);
                conf += Math.min(30, (close - neck) / neck * 100);
                conf += Math.min(10, (r.r4LowDiffMax() - diff) / r.r4LowDiffMax() * 10);
                return new AiguSignal(AiguRule.R4_DOUBLE_BOTTOM, AiguSide.BULL, clamp(conf),
                    last, "双底 " + num(l1) + "/" + num(l2) + " · 颈线 " + num(neck)
                        + " · 量比 " + num(c.volRatio()) + "x");
            }
        }
        return null;
    }

    /**
     * R4 家族的头肩底 — 理论上是双底的三次确认，但实测触发密度过高
     * （64 次/2025-01→2026-08，挤占槽位），固定为**仅观察**，不参与触发。
     */
    public static AiguSignal r4HeadShoulders(List<? extends KLineBar> bars, AiguContext c) {
        if (!AiguSignalDetector.headShouldersBottom(bars)) return null;
        return new AiguSignal(AiguRule.R4_HEAD_SHOULDERS, AiguSide.BULL, 60, c.index(),
            "头肩底颈线突破（仅观察）");
    }

    // ═══════════════════════════════════════════════════════════
    // R5 空头三浪跌见反弹
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：清晰的（无争议）三浪下跌末端；第三浪末端放量逆击止跌 → 买。
     *
     * <p>本方法只判"三浪末端"这一个前提，单独不构成买点（原文要求叠加逆击）；
     * 框架会把 R5 作为观察项，并在 R2/R8 同时出现时给触发信号加权。
     */
    public static AiguSignal r5(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var wave = c.wave();
        if (wave == null || !wave.clear() || !wave.threeWaveDown()) return null;
        if (!c.nearPivot(3)) return null;
        var legs = wave.legs();
        if (legs.size() < 5) return null;
        WaveLeg l1 = legs.get(legs.size() - 5);
        WaveLeg l3 = legs.get(legs.size() - 3);
        WaveLeg l5 = legs.get(legs.size() - 1);

        double vol1 = AiguPrimitives.avgVolume(bars, l1.fromIndex(), l1.toIndex());
        double vol5 = AiguPrimitives.avgVolume(bars, l5.fromIndex(), l5.toIndex());
        double dry = vol1 > 0 ? 1 - vol5 / vol1 : 0;
        double thirdDepth = -l5.changePct();

        double conf = 50;
        conf += Math.min(20, Math.max(0, thirdDepth - 0.05) * 200);
        conf += Math.min(15, Math.max(0, dry) * 30);
        conf += Math.min(15, Math.max(0, (Math.abs(l1.changePct()) - Math.abs(l5.changePct()))
            / Math.abs(l1.changePct()) * 30));
        return new AiguSignal(AiguRule.R5_THREE_WAVE_DOWN, AiguSide.BULL, clamp(conf), c.index(),
            "三浪下跌末端 · 第三浪 " + pct(l5.changePct()) + " · 量能萎缩 "
                + pct(dry));
    }

    // ═══════════════════════════════════════════════════════════
    // R6 次新股牛股形态
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文四种模板：①首日长阴→次日逆击涨停；②首日长阴→次日吞没；
     * ③长阴→缩量十字星→放量长阳（晨星）；④多方尖兵。
     *
     * <p>只对上市前 {@code r6MaxListedBars} 根内的股票生效；调用方需传自上市起的 bars。
     * 涨停无法可靠判定（不同板块幅度不同），用"长阳反包 + 放量"近似。
     */
    public static AiguSignal r6(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        if (!c.newlyListed() || c.listedBars() > r.r6MaxListedBars()) return null;
        int i = c.index();
        if (i < 3) return null;

        KLineBar today = bars.get(i), prev = bars.get(i - 1), prev2 = bars.get(i - 2);
        double prevBody = bodyRatio(prev);
        double todayBody = bodyRatio(today);
        boolean prevLongBear = prevBody < -0.5;

        // ① 长阴 → 次日放量长阳反包
        if (prevLongBear && todayBody >= r.r6BodyMin() && c.volRatio() >= r.r6VolMin()
                && c.close() >= prev.open().doubleValue()) {
            double conf = 55 + Math.min(15, (todayBody - r.r6BodyMin()) * 100)
                + Math.min(15, (c.volRatio() - r.r6VolMin()) * 10);
            return new AiguSignal(AiguRule.R6_IPO_PATTERN, AiguSide.BULL, clamp(conf), i,
                "次新①长阴反包 · 实体 " + pct(todayBody) + " · 量比 " + num(c.volRatio()) + "x");
        }
        // ③ 长阴 → 缩量小实体 → 放量长阳（晨星）
        double prev2Body = bodyRatio(prev2);
        if (prev2Body < -0.5 && Math.abs(prevBody) < 0.30
                && prev.volume() < AiguPrimitives.avgVolume(bars, i - 6, i - 3)
                && todayBody >= r.r6BodyMin() && c.volRatio() >= r.r6VolMin()) {
            double conf = 55 + Math.min(15, Math.abs(prev2Body) * 30)
                + Math.min(15, (c.volRatio() - r.r6VolMin()) * 10);
            return new AiguSignal(AiguRule.R6_IPO_PATTERN, AiguSide.BULL, clamp(conf), i,
                "次新③晨星 · 缩量十字星后放量长阳 · 量比 " + num(c.volRatio()) + "x");
        }
        // ④ 多方尖兵：连续三根阳线、收盘递升、上影短
        boolean threeSoldiers = true;
        for (int k = i - 2; k <= i; k++) {
            KLineBar b = bars.get(k);
            if (b.close().compareTo(b.open()) <= 0) { threeSoldiers = false; break; }
            if (bodyRatio(b) < 0.5) { threeSoldiers = false; break; }
            if (k > i - 2 && b.close().compareTo(bars.get(k - 1).close()) <= 0) {
                threeSoldiers = false; break;
            }
        }
        if (threeSoldiers && c.volRatio() >= r.r6VolMin()) {
            return new AiguSignal(AiguRule.R6_IPO_PATTERN, AiguSide.BULL, 58, i,
                "次新④多方尖兵 · 三连阳 · 量比 " + num(c.volRatio()) + "x");
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════
    // R7 超买区多头再放量歼空头 = 超级强势
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：超买区反复放量上攻尽歼获利盘，后缩量上涨（跌无可跌）→ 涨幅可观。
     */
    public static AiguSignal r7(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        if (c.rsi() < r.r7RsiMin()) return null;
        if (c.profitRatio() < r.r7ProfitMin()) return null;
        if (c.bias20() <= 0) return null;
        if (c.changePct() <= 0) return null;

        int spikes = 0;
        for (int k = c.index() - r.r7Window() + 1; k <= c.index(); k++) {
            if (k < 1) continue;
            if (AiguPrimitives.volRatio(bars, k, 20) >= r.r7VolSpike()
                    && bars.get(k).close().compareTo(bars.get(k - 1).close()) > 0) spikes++;
        }
        if (spikes < 2) return null;
        double v3 = AiguPrimitives.avgVolume(bars, c.index() - 2, c.index());
        double v10 = AiguPrimitives.avgVolume(bars, c.index() - 9, c.index());
        if (v10 <= 0 || v3 >= v10) return null;  // 末端必须缩量上涨

        double conf = 40
            + Math.min(20, (c.rsi() - r.r7RsiMin()) * 1.5)
            + Math.min(20, (c.profitRatio() - r.r7ProfitMin()) * 100)
            + Math.min(20, (v10 - v3) / v10 * 50);
        return new AiguSignal(AiguRule.R7_STRONG_BULL, AiguSide.BULL, clamp(conf), c.index(),
            "超买(" + num(c.rsi()) + ")获利盘 " + pct(c.profitRatio())
                + " · 放量推进 " + spikes + " 次 · 缩量上涨");
    }

    // ═══════════════════════════════════════════════════════════
    // R8 缩量下跌健康释放 + 止跌确认
    // ═══════════════════════════════════════════════════════════

    /**
     * 原文：下跌中明显缩量（越缩越好）= 空头健康释放，后续多头铺垫。
     * 量化：前 {@code r8Lookback} 日跌幅 ≥ 阈值；昨日收盘创窗口新低且量能接近新低；
     * 今日收阳确认。
     */
    public static AiguSignal r8(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        int y = c.index() - 1;
        if (y < r.r8Lookback() + 1) return null;
        KLineBar yb = bars.get(y);
        double low = Double.MAX_VALUE, minVol = Long.MAX_VALUE, sumVol = 0;
        for (int k = y - r.r8Lookback() + 1; k <= y; k++) {
            low = Math.min(low, bars.get(k).close().doubleValue());
            minVol = Math.min(minVol, bars.get(k).volume());
            sumVol += bars.get(k).volume();
        }
        double base = bars.get(y - r.r8Lookback() + 1).close().doubleValue();
        double drop = base > 0 ? yb.close().doubleValue() / base - 1 : 0;
        if (drop > -r.r8DropMin()) return null;
        if (yb.close().doubleValue() > low) return null;
        if (yb.volume() > minVol * r.r8VolMax()) return null;
        if (c.close() <= c.open()) return null;

        double avgVol = sumVol / r.r8Lookback();
        double volRatio = avgVol > 0 ? yb.volume() / avgVol : 1;
        double todayBody = c.open() > 0 ? (c.close() - c.open()) / c.open() : 0;
        double conf = 0;
        conf += Math.min(40, (Math.abs(drop) - r.r8DropMin()) * 200);
        conf += Math.min(30, (1 - Math.min(1, volRatio)) * 30);
        conf += Math.min(30, todayBody * 100);
        conf += 30;  // 价量背离：价创新低 + 量能枯竭（与本规则前提同义）
        return new AiguSignal(AiguRule.R8_HEALTHY_EXHAUST, AiguSide.BULL, clamp(conf), c.index(),
            "缩量新低(" + pct(drop) + ") · 量能仅为均量 " + pct(volRatio)
                + " · 今日收阳");
    }

    // ═══════════════════════════════════════════════════════════
    // 空头镜像（A股个股不可做空：只用于否决/离场）
    // ═══════════════════════════════════════════════════════════

    /** 空头有效逆击：上涨末端放量长阴反包前阳。 */
    public static AiguSignal shortReversal(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        if (!c.prevBull()) return null;
        if (c.bodyRatio() >= -r.r2BodyMin()) return null;
        if (c.volRatio() < r.r2VolMin()) return null;
        if (c.index() < r.r2TrendLookback()) return null;
        double trendRef = bars.get(c.index() - r.r2TrendLookback()).close().doubleValue();
        if (trendRef >= c.close()) return null;  // 上涨趋势前提
        double prevOpen = bars.get(c.index() - 1).open().doubleValue();
        if (c.close() > prevOpen) return null;

        double conf = Math.min(40, (c.volRatio() - r.r2VolMin()) * 20)
            + Math.min(30, (-c.bodyRatio() - r.r2BodyMin()) * 100)
            + Math.min(30, Math.max(0, (prevOpen - c.close()) / prevOpen * 100));
        return new AiguSignal(AiguRule.SHORT_REVERSAL, AiguSide.BEAR, clamp(conf), c.index(),
            "放量长阴反包 · 量比 " + num(c.volRatio()) + " · 实体 " + pct(c.bodyRatio()));
    }

    /** 空头双顶：高位两个高点相近，放量跌破颈线。 */
    public static AiguSignal shortDoubleTop(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        var r = cfg.rules();
        int last = c.index();
        if (last < 122 || c.pos52w() < 0.60) return null;
        if (c.volRatio() < r.r4VolMin()) return null;
        for (int i2 = last - 4; i2 >= Math.max(last - r.r4MaxGap(), 12); i2--) {
            for (int i1 = i2 - r.r4MinGap(); i1 >= Math.max(last - 60, 2); i1--) {
                double h1 = bars.get(i1).high().doubleValue();
                double h2 = bars.get(i2).high().doubleValue();
                double diff = Math.abs(h1 - h2) / Math.min(h1, h2);
                if (diff > r.r4LowDiffMax()) continue;
                double neck = Double.MAX_VALUE;
                for (int k = i1; k <= i2; k++) {
                    neck = Math.min(neck, bars.get(k).low().doubleValue());
                }
                if (c.close() > neck * 0.99) continue;
                if (bars.get(last - 1).close().doubleValue() < neck * 0.99) continue;
                double conf = 45 + Math.min(25, (r.r4LowDiffMax() - diff) * 500)
                    + Math.min(30, (c.volRatio() - r.r4VolMin()) * 15);
                return new AiguSignal(AiguRule.SHORT_DOUBLE_TOP, AiguSide.BEAR, clamp(conf), last,
                    "高位双顶破位 · 颈线 " + num(neck) + " · 量比 " + num(c.volRatio()) + "x");
            }
        }
        return null;
    }

    /** 多头耗尽：价创新高且量创新高（买盘高潮），或人人获利（P→1）+ 放量滞涨。 */
    public static AiguSignal shortExhaustion(List<? extends KLineBar> bars, AiguContext c, AiguConfig cfg) {
        int last = c.index();
        if (last < 25) return null;
        double maxHigh = 0, maxVol = 0;
        for (int k = last - 19; k <= last; k++) {
            maxHigh = Math.max(maxHigh, bars.get(k).high().doubleValue());
            maxVol = Math.max(maxVol, bars.get(k).volume());
        }
        boolean climax = c.high() >= maxHigh && c.volume() >= maxVol && c.pos52w() > 0.70;
        boolean profitOverload = c.profitRatio() > 0.92 && c.pos52w() > 0.70
            && c.changePct() < 0.01 && c.volRatio() > 1.5;
        if (!climax && !profitOverload) return null;
        double conf = climax ? 45 : 40;
        if (profitOverload) conf += 20;
        conf += Math.min(20, (c.profitRatio() - 0.8) * 100);
        return new AiguSignal(AiguRule.SHORT_EXHAUSTION, AiguSide.BEAR, clamp(conf), last,
            (climax ? "价量双高潮" : "获利盘 " + pct(c.profitRatio()) + " 放量滞涨"));
    }

    // ═══════════════════════════════════════════════════════════
    // 否决（沿用既有检测器，避免两套口径）
    // ═══════════════════════════════════════════════════════════

    public static AiguSignal distributionDay(List<? extends KLineBar> bars, AiguContext c) {
        if (!DistributionDayDetector.isDistributionDay(bars)) return null;
        double conf = 70 + (c.longUpperShadow() ? 10 : 0) + (c.weakClose() ? 10 : 0);
        return new AiguSignal(AiguRule.DISTRIBUTION_DAY, AiguSide.BEAR, clamp(conf), c.index(),
            "放量长上影/收盘低位/假突破（分时否决日线代理）");
    }

    public static AiguSignal accelTop(List<? extends KLineBar> bars, AiguContext c) {
        if (AiguSignalDetector.acceleration(bars) != AiguSignalDetector.Exhaustion.TOP) return null;
        return new AiguSignal(AiguRule.ACCEL_TOP, AiguSide.BEAR, 75, c.index(),
            "高位加速+放量 = 多头耗尽");
    }

    public static AiguSignal bearishStrike(List<? extends KLineBar> bars, AiguContext c) {
        var result = new CounterStrikeDetector().detect(bars);
        if (!result.hasActiveSignal()) return null;
        var s = result.latestSignal();
        if (s.type() != CounterStrikeDetector.StrikeType.BEARISH) return null;
        if (c.index() - s.barIndex() > 3) return null;
        return new AiguSignal(AiguRule.BEARISH_STRIKE, AiguSide.BEAR, clamp(s.confidence()),
            s.barIndex(), s.description());
    }

    // ═══════════════════════════════════════════════════════════
    // 工具
    // ═══════════════════════════════════════════════════════════

    static double bodyRatio(KLineBar b) {
        double range = b.high().doubleValue() - b.low().doubleValue();
        if (range <= 0) return 0;
        return (b.close().doubleValue() - b.open().doubleValue()) / range;
    }

    static boolean isSwingLow(List<? extends KLineBar> bars, int i, int width) {
        double low = bars.get(i).low().doubleValue();
        for (int k = Math.max(0, i - width); k <= Math.min(bars.size() - 1, i + width); k++) {
            if (bars.get(k).low().doubleValue() < low) return false;
        }
        return true;
    }

    /** i1 之前的最近摆动高点索引（没有则 -1）。 */
    private static int priorSwingHigh(List<? extends KLineBar> bars, int i1) {
        double best = -1;
        int bestIdx = -1;
        for (int k = Math.max(0, i1 - 40); k < i1 - 2; k++) {
            double h = bars.get(k).high().doubleValue();
            if (h > best) { best = h; bestIdx = k; }
        }
        return bestIdx;
    }

    private static double clamp(double v) { return Math.max(0, Math.min(100, v)); }
    private static String num(double v) { return String.format("%.2f", v); }
    private static String pct(double v) { return String.format("%.1f%%", v * 100); }
}
