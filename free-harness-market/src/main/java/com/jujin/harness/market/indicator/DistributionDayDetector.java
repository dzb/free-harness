package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import java.util.List;

/**
 * 出货日检测器 — 艾古"分时图一票否决"的日线代理(原文第十章)。
 *
 * <p>分时的冲高回落、震荡放量、逆势深砸, 在日线上表现为
 * "盘中强(创新高/冲高)但收盘弱 + 放量"。三种日线指纹:
 *
 * <ul>
 *   <li><b>长上影</b> (盘中冲高被深砸): (high − max(o,c)) / (high−low) &gt; 0.6</li>
 *   <li><b>收盘低位</b> (尾盘空头主导): (close − low) / (high−low) &lt; 0.3</li>
 *   <li><b>假突破</b> (突破遭遇阻击): 盘中创 lookback 新高但收盘未站上</li>
 * </ul>
 *
 * <p>触发: 放量(V &gt; 1.5×MA20) 且 [(长上影 ∧ 收盘低位) ‖ 假突破] → 否决当日买点。
 *
 * <p>豁免: 超买区良性回吐通常只是小上影/收盘不低, 阈值天然排除 —
 * 符合原文"超买区间的回落可当正常回吐", 无需额外白名单。
 */
public final class DistributionDayDetector {

    private DistributionDayDetector() {}

    /** 上影线占振幅比阈值。 */
    static final double UPPER_SHADOW_RATIO = 0.60;
    /** 收盘位于振幅低位阈值。 */
    static final double CLOSE_LOW_RATIO = 0.30;
    /** 放量阈值: 当日量 / 前20日均量。 */
    static final double VOLUME_RATIO = 1.50;
    /** 假突破回看窗口: 盘中创 N 日新高但收盘未站上。 */
    static final int BREAKOUT_LOOKBACK = 60;

    /**
     * 判定最后一根K线是否为出货日(否决买点)。
     *
     * @param bars 日K线, 最后一根 = 决策日; 至少需要 volumeMA 窗口+1 根
     */
    public static boolean isDistributionDay(List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < 21) return false;
        int n = bars.size();
        KLineBar b = bars.get(n - 1);

        double high = b.high().doubleValue();
        double low = b.low().doubleValue();
        double open = b.open().doubleValue();
        double close = b.close().doubleValue();

        // 一字/无振幅不可判
        double range = high - low;
        if (range <= 0) return false;

        // 放量前置条件
        if (volumeRatio(bars, n - 1, 20) <= VOLUME_RATIO) return false;

        // 指纹1: 长上影 ∧ 收盘低位
        double upperShadow = (high - Math.max(open, close)) / range;
        double closePos = (close - low) / range;
        boolean shakeoutAndSink = upperShadow > UPPER_SHADOW_RATIO
            && closePos < CLOSE_LOW_RATIO;

        // 指纹2: 假突破 — 盘中创 lookback 新高但收盘未站上
        int lb = Math.min(BREAKOUT_LOOKBACK, n - 1);
        double priorHigh = 0;
        for (int i = n - 1 - lb; i < n - 1; i++) {
            double h = bars.get(i).high().doubleValue();
            if (h > priorHigh) priorHigh = h;
        }
        boolean falseBreakout = high > priorHigh && close < priorHigh;

        return shakeoutAndSink || falseBreakout;
    }

    /** bars[index] 相对前 period 根均量的量比。 */
    private static double volumeRatio(List<? extends KLineBar> bars, int index, int period) {
        double vol = bars.get(index).volume();
        if (vol <= 0) return 0;
        double sum = 0;
        int count = 0;
        for (int i = Math.max(0, index - period); i < index; i++) {
            sum += bars.get(i).volume();
            count++;
        }
        double avg = count > 0 ? sum / count : 1;
        return avg > 0 ? vol / avg : 0;
    }
}
