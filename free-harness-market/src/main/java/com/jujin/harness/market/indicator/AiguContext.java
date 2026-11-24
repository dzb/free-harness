package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import java.time.LocalDate;
import java.util.List;

/**
 * 艾古框架的决策上下文 — 在某一根K线上一次性算齐全部基元。
 *
 * <p>规则层只读本对象，不再各自重复扫 bars；这是"先算中间变量，再判规则"
 * 的落地方式（原文第二节）。
 */
public record AiguContext(
    int index,
    LocalDate date,
    double open, double high, double low, double close, double prevClose,
    double changePct, double gapPct,
    double range, double bodyRatio,      // bodyRatio 带符号：(close-open)/range
    double upperShadow, double lowerShadow, double closePos,
    double volume, double volMa, double volRatio, double volRatio5to20,
    double rsi, double bias20, double bias60, double ma20,
    double atr, double atrPct,
    double pos52w, double pos120,
    double profitRatio, double profitRatio5Ago,
    AiguPrimitives.Box box, AiguPrimitives.Box box20,
    AiguPrimitives.Pressure pressure,
    AiguPrimitives.WaveCount wave,
    boolean newlyListed, int listedBars,
    boolean prevBear, boolean prevBull
) {

    /** 上下文为空（数据不足）。 */
    public static AiguContext empty() {
        return new AiguContext(-1, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 1, 50, 0, 0, 0, 0, 0, 0.5, 0.5, 0, 0,
            null, null, AiguPrimitives.Pressure.invalid(0),
            AiguPrimitives.WaveCount.unclear("无数据"), false, 0, false, false);
    }

    public boolean valid() { return index >= 0; }

    public boolean overbought() { return rsi >= 70; }
    public boolean oversold() { return rsi <= 30; }

    /** 长上影：盘中冲高被深砸。 */
    public boolean longUpperShadow() { return upperShadow > 0.60; }
    /** 收盘低位：尾盘空头主导。 */
    public boolean weakClose() { return closePos < 0.30; }
    /** 获利盘在增加（公理一：向抛压最大方向移动）。 */
    public boolean profitRising() { return profitRatio > profitRatio5Ago; }

    /** 上方有近处 HVN 且筹码占比不低。 */
    public boolean overheadNear(double nearPct, double shareMin) {
        return pressure.valid() && pressure.nearestHvnDistance() > 0
            && pressure.nearestHvnDistance() <= nearPct
            && pressure.nearestHvnShare() >= shareMin;
    }

    /** 决策日是否在最近 n 根内接近某个转折点。 */
    public boolean nearPivot(int n) {
        return wave != null && wave.lastPivotIndex() >= 0 && index - wave.lastPivotIndex() <= n;
    }

    /** 一次性算齐。bars 的最后一根 = 决策日。 */
    public static AiguContext compute(List<? extends KLineBar> bars, AiguConfig.Primitives p) {
        if (bars == null || bars.size() < 2) return empty();
        int i = bars.size() - 1;
        KLineBar b = bars.get(i), prev = bars.get(i - 1);

        double open = b.open().doubleValue();
        double high = b.high().doubleValue();
        double low = b.low().doubleValue();
        double close = b.close().doubleValue();
        double prevClose = prev.close().doubleValue();
        double range = high - low;
        double bodyRatio = range > 0 ? (close - open) / range : 0;
        double upperShadow = range > 0 ? (high - Math.max(open, close)) / range : 0;
        double lowerShadow = range > 0 ? (Math.min(open, close) - low) / range : 0;
        double closePos = range > 0 ? (close - low) / range : 0.5;
        double changePct = prevClose > 0 ? close / prevClose - 1 : 0;
        double gapPct = prevClose > 0 && open > 0 ? open / prevClose - 1 : 0;

        double volMa = AiguPrimitives.avgVolume(bars, i - p.volumeMa(), i - 1);
        double volRatio = volMa > 0 ? b.volume() / volMa : 0;
        double v5 = AiguPrimitives.avgVolume(bars, i - 4, i);
        double v20 = AiguPrimitives.avgVolume(bars, i - 19, i);
        double volRatio5to20 = v20 > 0 ? v5 / v20 : 1;

        double ma20 = 0;
        if (i >= 19) {
            double sum = 0;
            for (int k = i - 19; k <= i; k++) sum += bars.get(k).close().doubleValue();
            ma20 = sum / 20;
        }
        double atr = AiguPrimitives.atr(bars, i, 14);
        double atrPct = close > 0 ? atr / close : 0;

        double pos52w = AiguPrimitives.pricePosition(bars, i, Math.max(20, p.positionLookback()));
        double pos120 = AiguPrimitives.pricePosition(bars, i, 120);
        double profit = AiguPrimitives.profitRatio(bars, i, p.profitLookback(), p.profitHalfLife());
        double profit5 = i >= 5
            ? AiguPrimitives.profitRatio(bars, i - 5, p.profitLookback(), p.profitHalfLife())
            : profit;

        var box = i >= 6 ? AiguPrimitives.box(bars, i, p.boxLookback()) : null;
        var box20 = i >= 6 ? AiguPrimitives.box(bars, i, 20) : null;
        var pressure = p.pressureLookback() > 0
            ? AiguPrimitives.pressure(bars, i, p.pressureLookback())
            : AiguPrimitives.Pressure.invalid(close);
        var wave = AiguPrimitives.waveCount(bars, i, p.waveLookback(), p.waveMinSwing());

        // 次新股：调用方需传"自上市以来"的 bars（策略侧固定取 500 自然日窗口）。
        // 不足 250 根说明上市不满约一年，首根即上市日。
        boolean newlyListed = bars.size() < 250;
        int listedBars = bars.size();

        return new AiguContext(i, b.date(), open, high, low, close, prevClose,
            changePct, gapPct, range, bodyRatio, upperShadow, lowerShadow, closePos,
            b.volume(), volMa, volRatio, volRatio5to20,
            AiguPrimitives.rsi(bars, i, p.rsiPeriod()),
            AiguPrimitives.bias(bars, i, 20),
            AiguPrimitives.bias(bars, i, 60),
            ma20, atr, atrPct,
            pos52w, pos120, profit, profit5,
            box, box20, pressure, wave,
            newlyListed, listedBars,
            prev.close().compareTo(prev.open()) < 0,
            prev.close().compareTo(prev.open()) > 0);
    }
}
