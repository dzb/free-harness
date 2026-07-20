package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import java.util.ArrayList;
import java.util.List;

/**
 * 逆击检测器 — 检测艾古理论中三类经典逆击信号:
 *
 * <ul>
 *   <li><b>阻击型逆击</b>: 空头抛压正盛时多头原地接住全部抛压(放量下跌→止跌→放量收阳)</li>
 *   <li><b>突击型逆击</b>: 多头主动上攻歼灭上方空头主力(放量突破前期HVN)</li>
 *   <li><b>空头逆击</b>: 走势极好+放量不涨，多头陷阱</li>
 * </ul>
 *
 * <p>逆击的本质 = 有效放量(歼灭对手有生力量的放量):
 * <ul>
 *   <li>突袭型: 空头在当前位置集结较多，多头突然攻击一举兜进</li>
 *   <li>诱敌深入型: 先做空头放量下跌之势，在多翻空前新多进场一举歼灭残余空头</li>
 * </ul>
 */
public final class CounterStrikeDetector {

    /** 逆击类型。 */
    public enum StrikeType {
        BLOCKING,       // 阻击型逆击 (多头原地接住空头抛压)
        ASSAULTING,     // 突击型逆击 (多头主动歼灭上方空头)
        BEARISH         // 空头逆击 (放量不涨，多头陷阱)
    }

    /** 逆击检测结果。 */
    public record StrikeSignal(
        StrikeType type,         // 逆击类型
        boolean detected,        // 是否检测到
        double confidence,       // 置信度 0-100
        int barIndex,            // 信号发生的K线索引
        String description       // 中文描述
    ) {}

    /** 全部检测结果聚合。 */
    public record DetectionResult(
        List<StrikeSignal> signals, // 所有检测到的逆击信号
        boolean hasActiveSignal,    // 最近20根K线内是否有有效逆击
        StrikeSignal latestSignal   // 最近信号(最近20根内)或空信号
    ) {
        static final StrikeSignal NONE = new StrikeSignal(null, false, 0, -1, "无逆击信号");
    }

    /**
     * 检测近 N 根K线中的所有逆击信号。
     * @param bars 日K线(至少60根)
     * @param profile 量能分布(用于突击型逆击验证)
     */
    public DetectionResult detect(List<? extends KLineBar> bars, VolumeProfileEngine.VolumeProfile profile) {
        if (bars == null || bars.size() < 60) {
            return new DetectionResult(List.of(), false, DetectionResult.NONE);
        }

        var signals = new ArrayList<StrikeSignal>();
        int n = bars.size();

        // ---- 1. 阻击型逆击: 放量下跌 → 止跌 → 放量收阳(3-5根K线内) ----
        StrikeSignal blocking = detectBlocking(bars, n);
        if (blocking.detected) signals.add(blocking);

        // ---- 2. 突击型逆击: 放量突破前期HVN ----
        StrikeSignal assaulting = detectAssaulting(bars, n, profile);
        if (assaulting.detected) signals.add(assaulting);

        // ---- 3. 空头逆击: 走势极好+放量不涨 ----
        StrikeSignal bearish = detectBearish(bars, n);
        if (bearish.detected) signals.add(bearish);

        // 最近信号
        StrikeSignal latest = DetectionResult.NONE;
        boolean hasActive = false;
        for (var s : signals) {
            if (n - 1 - s.barIndex < 20) { // 最近20根K线内
                if (!hasActive || s.barIndex > latest.barIndex) {
                    latest = s;
                    hasActive = true;
                }
            }
        }

        return new DetectionResult(List.copyOf(signals), hasActive, latest);
    }

    /**
     * 无量能分布时的简单重载。
     */
    public DetectionResult detect(List<? extends KLineBar> bars) {
        return detect(bars, null);
    }

    // ═══════════════════════════════════════════════════
    // 阻击型逆击
    // ═══════════════════════════════════════════════════

    /**
     * 检测阻击型逆击: 放量下跌 → 1-3根缩量止跌 → 放量收阳。
     *
     * <p>对应艾古"诱敌深入型"有效放量:
     * 先做空头放量下跌之势，在多翻空前新多进场一举歼灭残余空头。
     */
    private static StrikeSignal detectBlocking(List<? extends KLineBar> bars, int n) {
        // 向后扫描20根K线找模式: i=放量阴线, j=止跌, k=放量阳线
        int lookback = Math.min(20, n - 3);
        for (int i = n - lookback; i < n - 2; i++) {
            // 条件1: bar[i] = 放量阴线
            double volRatio = volRatioVsAvg(bars, i, 20);
            boolean isBearVol = volRatio > 1.5;
            boolean isBearCandle = bars.get(i).close().compareTo(bars.get(i).open()) < 0;
            if (!isBearVol || !isBearCandle) continue;

            // 查找后续止跌+放量阳线(最多往后5根)
            for (int k = i + 1; k < Math.min(n, i + 6); k++) {
                // 条件2: bar[k] = 放量阳线(止跌确认)
                double volRatioK = volRatioVsAvg(bars, k, 20);
                boolean isBullVol = volRatioK > 1.3;
                boolean isBullCandle = bars.get(k).close().compareTo(bars.get(k).open()) > 0;
                if (!isBullVol || !isBullCandle) continue;

                // 条件3: bar[k]收盘价 > bar[i]最低价(没被空头打穿)
                double closeK = bars.get(k).close().doubleValue();
                double lowI = bars.get(i).low().doubleValue();
                if (closeK <= lowI) continue;

                // 条件4: i到k之间价格没有过度下跌(跌幅收窄)
                double closeI = bars.get(i).close().doubleValue();
                double lowBetween = Double.MAX_VALUE;
                for (int m = i; m <= k; m++) {
                    lowBetween = Math.min(lowBetween, bars.get(m).low().doubleValue());
                }
                // 最低点不低于阴线收盘的97%(3%以内)
                if (lowBetween < closeI * 0.97) continue;

                // 计算置信度
                double conf = calcBlockingConfidence(volRatio, volRatioK, closeK, lowI);

                return new StrikeSignal(StrikeType.BLOCKING, true, conf, k,
                    String.format("阻击型逆击: 空头放量阴线后多头接回(量比%.1fx→%.1fx)", volRatio, volRatioK));
            }
        }
        return DetectionResult.NONE;
    }

    // ═══════════════════════════════════════════════════
    // 突击型逆击
    // ═══════════════════════════════════════════════════

    /**
     * 检测突击型逆击: 放量突破前期高量区(HVN)。
     *
     * <p>对应艾古"突袭型"有效放量:
     * 空头在当前位置集结较多(套牢盘集中区)，多头突然攻击一举兜进。
     */
    private static StrikeSignal detectAssaulting(List<? extends KLineBar> bars, int n,
                                                   VolumeProfileEngine.VolumeProfile profile) {
        if (profile == null || !profile.isValid()) return DetectionResult.NONE;

        double currentPrice = bars.get(n - 1).close().doubleValue();

        // 找最近5根K线中的放量阳线
        for (int i = Math.max(n - 5, 0); i < n; i++) {
            boolean isBullCandle = bars.get(i).close().compareTo(bars.get(i).open()) > 0;
            double volRatio = volRatioVsAvg(bars, i, 20);
            if (!isBullCandle || volRatio < 1.3) continue;

            double close = bars.get(i).close().doubleValue();

            // 检查当前价是否突破或接近VAH(价值区间上沿)
            // 如果VAH > 0 且 收盘价 >= VAH * 0.98
            if (profile.vah() > 0 && close >= profile.vah() * 0.98) {
                // 找到对应的HVN level
                double volAtLevel = 0;
                for (var lvl : profile.levels()) {
                    if (close >= lvl.priceBottom() && close <= lvl.priceTop()) {
                        volAtLevel = lvl.volume();
                        break;
                    }
                }
                // 突击型逆击必须歼灭对手: 量需要足够大
                if (volAtLevel > 0 && volAtLevel > profile.avgVolumePerLevel() * 0.8) {
                    double conf = Math.min(100, 50 + volRatio * 15);
                    return new StrikeSignal(StrikeType.ASSAULTING, true, conf, i,
                        String.format("突击型逆击: 放量突破HVN(量比%.1fx, 价%.2f)", volRatio, close));
                }
            }
        }
        return DetectionResult.NONE;
    }

    // ═══════════════════════════════════════════════════
    // 空头逆击
    // ═══════════════════════════════════════════════════

    /**
     * 检测空头逆击: 走势极好+放量不涨。
     *
     * <p>"越是明确的买点，越应该及时考虑回避风险"。
     * 经典特征: 走势极为漂亮, 市场一致看好 → 放量不涨(或放量微涨) → 后市大跌。
     */
    private static StrikeSignal detectBearish(List<? extends KLineBar> bars, int n) {
        // 最近5根K线中是否有放量不涨
        for (int i = Math.max(n - 5, 0); i < n; i++) {
            double volRatio = volRatioVsAvg(bars, i, 20);
            if (volRatio < 1.3) continue; // 需要放量

            // 放量微涨(涨<1%) 或 放量微跌(跌<0.5%)
            double change = bars.get(i).close().doubleValue() - bars.get(i).open().doubleValue();
            double chgPct;
            if (bars.get(i).open().doubleValue() > 0) {
                chgPct = change / bars.get(i).open().doubleValue();
            } else {
                chgPct = 0;
            }

            boolean isFlat;
            if (bars.get(i).close().compareTo(bars.get(i).open()) > 0) {
                isFlat = chgPct < 0.01; // 微涨
            } else {
                isFlat = chgPct > -0.005; // 微跌
            }
            if (!isFlat) continue;

            // 之前20根K线是否走势良好(上涨趋势)
            int start = Math.max(0, i - 20);
            double p20 = bars.get(start).close().doubleValue();
            double pNow = bars.get(i).close().doubleValue();
            double trend20 = p20 > 0 ? (pNow - p20) / p20 : 0;

            if (trend20 < 0.05) continue; // 前20根涨幅不足5%, 不是"走势良好"

            double conf = Math.min(100, 50 + volRatio * 10 + trend20 * 100);

            // 检查是否是高位(空头逆击在高位杀伤力最大)
            double pos52w = VolumePriceClassifier.calcPricePos52w(bars);
            if (pos52w > 0.70) conf = Math.min(100, conf + 15);

            return new StrikeSignal(StrikeType.BEARISH, true, conf, i,
                String.format("空头逆击: 前20日涨%.1f%%后放量(%.1fx)不涨, 警惕多头陷阱", trend20 * 100, volRatio));
        }
        return DetectionResult.NONE;
    }

    // ═══════════════════════════════════════════════════
    // 内部工具
    // ═══════════════════════════════════════════════════

    /** 计算bar[index]相对于过去period根K线均量的量比。 */
    private static double volRatioVsAvg(List<? extends KLineBar> bars, int index, int period) {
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

    /** 阻击型逆击置信度。 */
    private static double calcBlockingConfidence(double bearVolRatio, double bullVolRatio,
                                                   double closeK, double lowI) {
        double conf = 50;
        // 放量越充分越可信
        conf += Math.min(20, (bearVolRatio - 1.5) * 20);
        conf += Math.min(15, (bullVolRatio - 1.3) * 15);
        // 止跌越坚挺越可信(收盘远离最低点)
        double recovery = lowI > 0 ? (closeK - lowI) / lowI : 0;
        conf += Math.min(15, recovery * 100);
        return Math.min(100, conf);
    }
}
