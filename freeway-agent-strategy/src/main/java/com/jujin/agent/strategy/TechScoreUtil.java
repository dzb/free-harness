package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.indicator.TechnicalSummary;

import java.util.List;

/**
 * 技术评分共享工具 — 三处统一入口，确保回测/批量评分/凯利校准使用相同评分逻辑。
 *
 * <p>评分基准 50，范围 [0, 100]。
 * 阈值经回测校准（动量型回测收益 20.9%, 夏普 14.3）。
 */
public final class TechScoreUtil {

    private TechScoreUtil() {}

    /**
     * 对给定 K 线数据计算技术评分。
     *
     * @param bars 日线数据，至少 20 根
     * @return 0-100 评分，数据不足返回 30
     */
    /**
     * 对给定 K 线数据计算技术评分（使用默认阈值）。
     */
    public static double scoreTechnical(List<? extends KLineBar> bars) {
        return scoreTechnical(bars, 70, 5);
    }

    /**
     * 对给定 K 线数据计算技术评分（可调 RSI 超买和动量强阈值）。
     *
     * @param bars                 日线数据，至少 20 根
     * @param rsiOverbought        RSI 超买阈值 (当前默认 70, >此值扣过热)
     * @param momentumLookbackStrong chg5d 强势阈值 (当前默认 5, >此值加趋势分)
     * @return 0-100 评分，数据不足返回 30
     */
    public static double scoreTechnical(List<? extends KLineBar> bars,
                                         double rsiOverbought,
                                         double momentumLookbackStrong) {
        if (bars == null || bars.size() < 20) return 30;

        var ts = TechnicalSummary.compute(bars);
        if (ts == null) return 30;

        double score = 50;

        // 1. 趋势排列 (最多 ±20)  — TODO: 参数化
        if (ts.maAlignment() != null) {
            if (ts.maAlignment().contains("多头")) score += 20;
            else if (ts.maAlignment().contains("空头")) score -= 15;
            else score += 5;
        }

        // 2. 短期动量 (最多 ±15)
        if (ts.chg5d() != null) {
            double c = ts.chg5d().doubleValue();
            if (c > momentumLookbackStrong) score += 8;
            else if (c > 2) score += 6;
            else if (c > 0) score += 3;
            else if (c < -5) score -= 10;
            else if (c < -2) score -= 5;
        }
        if (ts.chg20d() != null) {
            double c = ts.chg20d().doubleValue();
            if (c > 10) score += 8;      // TODO: 参数化
            else if (c > 5) score += 4;
            else if (c > 0) score += 2;
            else if (c < -10) score -= 8;
            else if (c < -5) score -= 3;
        }

        // 3. MACD 信号 (最多 ±10)  — TODO: 参数化
        if (ts.macdSignal() != null) {
            if (ts.macdSignal().contains("金叉")) score += 10;
            else if (ts.macdSignal().contains("多头持续")) score += 4;
            else if (ts.macdSignal().contains("死叉")) score -= 8;
            else if (ts.macdSignal().contains("空头持续")) score -= 3;
        }

        // 4. RSI 位置 — 超买是反转信号扣分
        if (ts.rsi14() != null) {
            double r = ts.rsi14().doubleValue();
            if (r > 55 && r <= rsiOverbought) score += 6;
            else if (r > rsiOverbought) score -= 8;
            else if (r > 45) score += 3;      // TODO: 参数化
            else if (r < 25) score += 5;
            else if (r < 30) score -= 2;
        }

        // 5. 量价关系 (最多 ±15)  — TODO: 参数化
        if (ts.volDivergence() != null) {
            if (ts.volDivergence().contains("顶背离")) score -= 15;
            else if (ts.volDivergence().contains("底背离")) score += 8;
        }
        if (ts.volRatio() != null) {
            double vr = ts.volRatio().doubleValue();
            if (vr > 2.0) score += 3;
            else if (vr > 1.2) score += 2;
            else if (vr < 0.5) score -= 3;
        }

        // 6. 布林带位置 (最多 ±8)  — TODO: 参数化
        if (ts.bollPosition() != null) {
            if (ts.bollPosition().contains("下轨")) score += 6;
            else if (ts.bollPosition().contains("中轨上方")) score += 3;
            else if (ts.bollPosition().contains("上轨")) score -= 8;
        }

        // 7. 过热扣减
        int hotSignals = 0;
        if (ts.maAlignment() != null && ts.maAlignment().contains("多头")) hotSignals++;
        if (ts.macdSignal() != null && ts.macdSignal().contains("金叉")) hotSignals++;
        if (ts.volRatio() != null && ts.volRatio().doubleValue() > 1.5) hotSignals++;   // TODO: 参数化
        if (ts.chg5d() != null && ts.chg5d().doubleValue() > momentumLookbackStrong) hotSignals++;
        if (hotSignals >= 3) score -= 10;

        return clamp(score);
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }
}
