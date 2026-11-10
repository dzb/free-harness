package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import java.util.List;

/**
 * 艾古量化基元 — 理论公理的可计算原子量。
 *
 * <ul>
 *   <li><b>量比</b>: 当日量 / 前N日均量 (&gt;1.5放量, &lt;0.7缩量)</li>
 *   <li><b>RSI/乖离</b>: 超买超卖判定</li>
 *   <li><b>获利盘比例 P</b>: 换手衰减筹码模型 — 当前价下方筹码占比,
 *       所有人获利(P→1)=抛压最大(公理一)</li>
 *   <li><b>盘整箱体</b>: 区间 [L,U] 与相对宽度, 供 R1 震荡放量判定</li>
 * </ul>
 */
public final class AiguPrimitives {

    private AiguPrimitives() {}

    /** bars[i] 相对前 period 根均量的量比。 */
    public static double volRatio(List<? extends KLineBar> bars, int i, int period) {
        double vol = bars.get(i).volume();
        if (vol <= 0) return 0;
        double sum = 0;
        int count = 0;
        for (int k = Math.max(0, i - period); k < i; k++) {
            sum += bars.get(k).volume();
            count++;
        }
        double avg = count > 0 ? sum / count : 1;
        return avg > 0 ? vol / avg : 0;
    }

    /** Wilder RSI(14)。 */
    public static double rsi(List<? extends KLineBar> bars, int i, int n) {
        if (i < n) return 50;
        double gain = 0, loss = 0;
        for (int k = i - n + 1; k <= i; k++) {
            double chg = bars.get(k).close().doubleValue()
                - bars.get(k - 1).close().doubleValue();
            if (chg > 0) gain += chg; else loss -= chg;
        }
        if (loss == 0) return gain == 0 ? 50 : 100;
        double rs = (gain / n) / (loss / n);
        return 100 - 100 / (1 + rs);
    }

    /** 乖离率: 收盘价 / N日均线 − 1。 */
    public static double bias(List<? extends KLineBar> bars, int i, int maN) {
        if (i < maN - 1) return 0;
        double sum = 0;
        for (int k = i - maN + 1; k <= i; k++) sum += bars.get(k).close().doubleValue();
        double ma = sum / maN;
        return ma > 0 ? bars.get(i).close().doubleValue() / ma - 1 : 0;
    }

    /**
     * 获利盘比例 P ∈ [0,1] — 换手衰减筹码模型。
     *
     * <p>逐日累积筹码分布: 每日成交量按当日典型价 (H+L+C)/3 入账,
     * 存量筹码按当日换手率衰减 (旧筹码被换出)。P = 成本低于现价的筹码占比。
     * P→1 全员获利 = 抛压最大 (公理一"获利必回吐")。
     *
     * @param lookback 统计窗口(建议120交易日)
     */
    public static double profitRatio(List<? extends KLineBar> bars, int i, int lookback) {
        int start = Math.max(1, i - lookback + 1);
        // 价格桶: 以窗口内最低价为基准, 1% 一档
        double lo = Double.MAX_VALUE, hi = 0;
        for (int k = start; k <= i; k++) {
            double tp = typical(bars.get(k));
            lo = Math.min(lo, tp);
            hi = Math.max(hi, tp);
        }
        if (lo >= hi) return 0.5;
        int buckets = 100;
        double step = (hi - lo) / buckets;
        double[] chips = new double[buckets];
        double total = 0;

        for (int k = start; k <= i; k++) {
            KLineBar b = bars.get(k);
            long v = b.volume();
            if (v <= 0 || total <= 0) {
                // 首日直接入账
                if (v > 0) {
                    int idx = bucket(typical(b), lo, step, buckets);
                    chips[idx] += v;
                    total += v;
                }
                continue;
            }
            double decay = Math.min(0.9, (double) v / total);
            for (int m = 0; m < buckets; m++) chips[m] *= (1 - decay);
            total *= (1 - decay);
            int idx = bucket(typical(b), lo, step, buckets);
            chips[idx] += v;
            total += v;
        }
        double price = bars.get(i).close().doubleValue();
        double below = 0;
        for (int m = 0; m < buckets; m++) {
            if (lo + m * step <= price) below += chips[m];
        }
        return total > 0 ? below / total : 0.5;
    }

    /**
     * 盘整箱体 — 最近 lookback 根(不含当日)的 [L,U] 与宽度占比。
     *
     * @return null 当窗口不足; width=(U−L)/mid
     */
    public record Box(double low, double high, double width) {}

    public static Box box(List<? extends KLineBar> bars, int endIdx, int lookback) {
        int start = Math.max(0, endIdx - lookback);
        if (endIdx - start < 5) return null;
        double L = Double.MAX_VALUE, U = 0;
        for (int k = start; k < endIdx; k++) {
            L = Math.min(L, bars.get(k).low().doubleValue());
            U = Math.max(U, bars.get(k).high().doubleValue());
        }
        double mid = (L + U) / 2;
        return new Box(L, U, mid > 0 ? (U - L) / mid : 0);
    }

    private static double typical(KLineBar b) {
        return (b.high().doubleValue() + b.low().doubleValue()
            + b.close().doubleValue()) / 3;
    }

    private static int bucket(double price, double lo, double step, int buckets) {
        int idx = (int) ((price - lo) / step);
        return Math.max(0, Math.min(buckets - 1, idx));
    }
}
