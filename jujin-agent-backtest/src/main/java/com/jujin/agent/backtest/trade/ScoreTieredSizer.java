package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.strategy.StockScore;

/**
 * 评分分级 Sizer — 信号越强、仓位越大。
 *
 * <p>替代 {@code EntryMode} 的 FULL/HALF/QUARTER 逻辑。
 * 默认：≥80→100%, ≥70→50%, 其余→25%（小仓试错）。
 *
 * <p>可配置阈值和对应比例。
 */
public record ScoreTieredSizer(
    int    topTierThreshold,    // ≥此值，满仓（默认 80）
    double topTierRatio,        // 满仓比例（默认 1.0）
    int    midTierThreshold,    // ≥此值，半仓（默认 70）
    double midTierRatio,        // 半仓比例（默认 0.5）
    double baseRatio            // 基础比例（默认 0.25）
) implements Sizer {

    public ScoreTieredSizer() {
        this(80, 1.0, 70, 0.5, 0.25);
    }

    /** 动量型：三档分级，信号越强仓位越大。 */
    public static ScoreTieredSizer momentum() {
        return new ScoreTieredSizer();
    }

    /** 价值型：单档 SCALING，等额分配后由 PortfolioManager 管理渐进建仓。 */
    public static ScoreTieredSizer valueScaling() {
        return new ScoreTieredSizer(0, 0.5, 0, 0.5, 0.5);
    }

    /** GARP 型：全部满仓。 */
    public static ScoreTieredSizer garp() {
        return new ScoreTieredSizer(0, 1.0, 0, 1.0, 1.0);
    }

    @Override
    public double size(StockScore signal, MarketSnapshot snapshot,
                       double availableCash, double nav, int existingPositions) {
        double pool = Math.min(availableCash, nav / Math.max(1, existingPositions + 1));
        int score = signal.momentumScore() >= signal.valueScore()
                && signal.momentumScore() >= signal.garpScore()
            ? (int) signal.momentumScore()
            : (int) Math.max(signal.valueScore(), signal.garpScore());

        if (score >= topTierThreshold) return pool * topTierRatio;
        if (score >= midTierThreshold) return pool * midTierRatio;
        return pool * baseRatio;
    }
}
