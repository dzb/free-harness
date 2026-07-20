package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import java.util.List;

/**
 * 3×3 量价九宫格分类器 — 将最近 N 根日K线映射为价格方向×量能状态的离散分类。
 *
 * <p>艾古理论: 价格只有三种运动方向(上涨/下跌/盘整),
 * 成交量只有三种相对状态(放量/缩量/均量), 3×3=9 穷尽所有量价关系。
 *
 * <p>每格自有物理含义和置信度, 复合形态(如双向背离、逆击)
 * 由多根K线在九格间的时序切换模式定义。
 *
 * <p>输出始终包含 52 周价格位置(0.0-1.0)，用于位置感知判定。
 */
public final class VolumePriceClassifier {

    /** 价格方向三态。 */
    public enum PriceDir { UP, DOWN, FLAT }

    /** 量能状态三态。 */
    public enum VolState { HIGH, LOW, AVG }

    /** 九宫格分类结果。 */
    public record Classification(
        PriceDir priceDir,       // 价格方向
        VolState volState,       // 量能状态
        double confidence,       // 分类置信度 0-100
        double pricePos52w,      // 52周价格位置 0.0-1.0
        boolean isValid,         // 数据是否足够
        String label             // 中文标签: "放量上涨" "缩量盘整" 等
    ) {}

    // 价格方向阈值 (%) — 5日涨跌幅超此值为上/下，否则盘整
    private static final double PRICE_THRESHOLD = 0.03; // 3%
    // 量能状态阈值 — 5日/20日均量比
    private static final double VOL_HIGH_THRESHOLD = 1.20; // 放量>1.2x
    private static final double VOL_LOW_THRESHOLD = 0.80;  // 缩量<0.8x

    private static final PriceDir[] DIRS = PriceDir.values();
    private static final VolState[] VOLS = VolState.values();

    /**
     * 分类最近 N 根K线的量价状态（默认用5日趋势判方向, 20日量比较判量能）。
     * 要求 bars.size() >= 20。
     */
    public Classification classify(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 20) {
            return new Classification(PriceDir.FLAT, VolState.AVG, 0, 0.5, false, "数据不足");
        }

        // 价格方向: 5日价格变化率
        double pNow = bars.get(n - 1).close().doubleValue();
        double p5 = bars.get(n - 5).close().doubleValue();
        double pChgPct = p5 > 0 ? (pNow - p5) / p5 : 0;

        PriceDir priceDir;
        if (pChgPct > PRICE_THRESHOLD) priceDir = PriceDir.UP;
        else if (pChgPct < -PRICE_THRESHOLD) priceDir = PriceDir.DOWN;
        else priceDir = PriceDir.FLAT;

        // 量能状态: 5日均量 / 20日均量
        double vSum5 = 0, vSum20 = 0;
        for (int i = n - 5; i < n; i++) vSum5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vSum20 += bars.get(i).volume();
        double vAvg5 = vSum5 / 5;
        double vAvg20 = vSum20 / 20;
        double volRatio = vAvg20 > 0 ? vAvg5 / vAvg20 : 1;

        VolState volState;
        if (volRatio > VOL_HIGH_THRESHOLD) volState = VolState.HIGH;
        else if (volRatio < VOL_LOW_THRESHOLD) volState = VolState.LOW;
        else volState = VolState.AVG;

        // 52周位置
        double pricePos52w = calcPricePos52w(bars);

        // 置信度: 距离边界的远近
        double conf = calcConfidence(pChgPct, volRatio);

        // 中文标签
        String label = labelFor(priceDir, volState);

        return new Classification(priceDir, volState, conf, pricePos52w, true, label);
    }

    /** 分类最近N根K线 + 显式指定分析周期长度。 */
    public Classification classify(List<? extends KLineBar> bars, int lookbackDays) {
        if (bars.size() < Math.max(lookbackDays, 20)) {
            return new Classification(PriceDir.FLAT, VolState.AVG, 0, 0.5, false, "数据不足");
        }
        int n = bars.size();
        double pNow = bars.get(n - 1).close().doubleValue();
        double pPast = bars.get(n - lookbackDays).close().doubleValue();
        double pChgPct = pPast > 0 ? (pNow - pPast) / pPast : 0;

        PriceDir priceDir;
        if (pChgPct > PRICE_THRESHOLD) priceDir = PriceDir.UP;
        else if (pChgPct < -PRICE_THRESHOLD) priceDir = PriceDir.DOWN;
        else priceDir = PriceDir.FLAT;

        // 量能对比周期固定 20日
        double vSum5 = 0, vSum20 = 0;
        for (int i = n - 5; i < n; i++) vSum5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vSum20 += bars.get(i).volume();
        double vAvg5 = vSum5 / 5;
        double vAvg20 = vSum20 / 20;
        double volRatio = vAvg20 > 0 ? vAvg5 / vAvg20 : 1;

        VolState volState;
        if (volRatio > VOL_HIGH_THRESHOLD) volState = VolState.HIGH;
        else if (volRatio < VOL_LOW_THRESHOLD) volState = VolState.LOW;
        else volState = VolState.AVG;

        double pricePos52w = calcPricePos52w(bars);
        double conf = calcConfidence(pChgPct, volRatio);
        String label = labelFor(priceDir, volState);

        return new Classification(priceDir, volState, conf, pricePos52w, true, label);
    }

    // ── 内部 ───────────────────────────────────────

    /** 52周价格位置 0.0-1.0。 */
    public static double calcPricePos52w(List<? extends KLineBar> bars) {
        int n = Math.min(bars.size(), 250);
        double last = bars.get(bars.size() - 1).close().doubleValue();
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            double c = bars.get(i).close().doubleValue();
            if (c > 0) { lo = Math.min(lo, c); hi = Math.max(hi, c); }
        }
        if (hi <= lo) return 0.5;
        return (last - lo) / (hi - lo);
    }

    /** 置信度: 价格方向越远离阈值越高, 量比越远离阈值越高。 */
    private static double calcConfidence(double pChgPct, double volRatio) {
        double pDist = Math.abs(pChgPct) / PRICE_THRESHOLD; // 1.0 = 边界
        double vDist;
        if (volRatio > 1.0) vDist = volRatio / VOL_HIGH_THRESHOLD;
        else vDist = volRatio / VOL_LOW_THRESHOLD; // <1时缩量

        double raw = (Math.min(pDist, 3.0) / 3.0
                    + Math.min(vDist, 3.0) / 3.0) * 50;
        return Math.max(0, Math.min(100, raw));
    }

    /** 九宫格中文标签。 */
    private static String labelFor(PriceDir dir, VolState vol) {
        return switch (dir) {
            case UP   -> switch (vol) {
                case HIGH -> "放量上涨";
                case LOW  -> "缩量上涨";
                case AVG  -> "均量上涨";
            };
            case DOWN -> switch (vol) {
                case HIGH -> "放量下跌";
                case LOW  -> "缩量下跌";
                case AVG  -> "均量下跌";
            };
            case FLAT -> switch (vol) {
                case HIGH -> "放量盘整";
                case LOW  -> "缩量盘整";
                case AVG  -> "均量盘整";
            };
        };
    }
}
