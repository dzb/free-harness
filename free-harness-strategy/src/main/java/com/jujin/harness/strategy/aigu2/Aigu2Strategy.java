package com.jujin.harness.strategy.aigu2;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.market.indicator.AiguAssessment;
import com.jujin.harness.market.indicator.AiguConfig;
import com.jujin.harness.market.indicator.AiguSignal;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.aigu.AiguEngine;
import com.jujin.harness.strategy.aigu.AiguPolicy;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;

import java.time.LocalDate;
import java.util.List;

/**
 * 研究 aigu2 的兼容适配器 — 逻辑已收敛到 {@link AiguEngine} + {@link AiguPolicy#research}。
 *
 * <p>保留此类是为了兼容旧测试/文档；新代码应直接用 {@link AiguEngine}。
 */
@Deprecated
public final class Aigu2Strategy implements TradingStrategy {

    private final AiguEngine delegate;

    public Aigu2Strategy(Aigu2Params params, TimingPolicy timing, KLineStore klineStore) {
        this.delegate = new AiguEngine(AiguPolicy.research(params), timing, klineStore);
    }

    static AiguConfig aigu2Config() {
        return AiguPolicy.aigu2Config();
    }

    static AiguSignal.AiguRule exitVeto(AiguAssessment a) {
        return AiguEngine.researchExitRule(a);
    }

    static double composeEts(double baseScore, double confidence,
                             double rankWeight, double confidenceWeight) {
        return AiguEngine.composeEts(baseScore, confidence, rankWeight, confidenceWeight);
    }

    static double riskBudgetScale(double drawdown, double warnDd, double severeDd,
                                  double warnScale, double severeScale) {
        return AiguEngine.riskBudgetScale(drawdown, warnDd, severeDd, warnScale, severeScale);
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
