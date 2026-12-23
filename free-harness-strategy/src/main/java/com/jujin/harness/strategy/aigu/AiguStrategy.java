package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;

import java.time.LocalDate;
import java.util.List;

/**
 * 生产 aigu 的兼容适配器 — 逻辑已收敛到 {@link AiguEngine} + {@link AiguPolicy#production}。
 *
 * <p>保留此类是为了兼容旧测试、文档与外部构造方式；新代码应直接用 {@link AiguEngine}。
 */
@Deprecated
public final class AiguStrategy implements TradingStrategy {

    public static final String ETS_RANK_WEIGHT_KEY = "aigu.ets.rankWeight";
    public static final String ETS_CONFIDENCE_WEIGHT_KEY = "aigu.ets.confidenceWeight";
    public static final double ETS_RANK_WEIGHT_DEFAULT = AiguEngine.ETS_RANK_WEIGHT_DEFAULT;
    public static final double ETS_CONFIDENCE_WEIGHT_DEFAULT = AiguEngine.ETS_CONFIDENCE_WEIGHT_DEFAULT;

    private final AiguEngine delegate;

    public AiguStrategy(AiguTradeParams tp, TimingPolicy timing, KLineStore klineStore) {
        this.delegate = new AiguEngine(AiguPolicy.production(tp), timing, klineStore);
    }

    static double composeEts(double baseScore, double confidence,
                             double rankWeight, double confidenceWeight) {
        return AiguEngine.composeEts(baseScore, confidence, rankWeight, confidenceWeight);
    }

    static double riskBudgetScale(double drawdown, double warnDd, double severeDd,
                                  double warnScale, double severeScale) {
        return AiguEngine.riskBudgetScale(drawdown, warnDd, severeDd, warnScale, severeScale);
    }

    static boolean regime0TrailHit(double returnPct, double peak, double px, double trailPct) {
        return AiguEngine.regime0TrailHit(returnPct, peak, px, trailPct);
    }

    static double weakTimingScale(double timingScore, double halfBelow) {
        return AiguEngine.weakTimingScale(timingScore, halfBelow);
    }

    @Override public String strategyId() { return delegate.strategyId(); }

    @Override public double score(StockFactors factors) { return delegate.score(factors); }

    @Override public boolean applyIndustryNormalization() {
        return delegate.applyIndustryNormalization();
    }

    @Override public boolean excludeBse() { return delegate.excludeBse(); }

    @Override public boolean gatesPass(List<String> fundLines) {
        return delegate.gatesPass(fundLines);
    }

    @Override public java.util.function.Predicate<com.jujin.harness.strategy.FactorPanel.Row>
            panelGate() { return delegate.panelGate(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                List<Position> holdings, double availableCash,
                                List<StockScore> todayRanked) {
        return delegate.evaluate(date, snapshot, holdings, availableCash, todayRanked);
    }
}
