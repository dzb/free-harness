package com.jujin.agent.strategy.aigu;

import com.jujin.agent.backtest.PortfolioManager;
import com.jujin.agent.strategy.BatchFactorPipeline;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.runtime.ScoringSignalProvider;
import com.jujin.agent.strategy.runtime.StrategyDescriptor;
import com.jujin.agent.strategy.runtime.TimingPolicy;
import com.jujin.agent.strategy.runtime.TradingStrategy;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.service.StockInfoIndex;
import com.jujin.agent.data.service.SectorRSService;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

/** 艾古形态策略贡献 — 事件驱动, 与因子三策略并列。 */
public final class AiguPlugin implements StrategyDescriptor {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;

    private final AiguTradeParams params = AiguTradeParams.defaults();
    private final TimingPolicy timing = new TimingPolicy(
        TimingPolicy.TimingMode.NEUTRAL, new double[]{75, 50, 35, 0}, 0.25, 0.15, new int[]{4, 4, 5});

    @Inject
    public AiguPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                      KlineStore klineStore, FinDataStore finDataStore,
                      SectorHeatService sectorHeatService,
                      BatchFactorPipeline batchPipeline) {
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.batchPipeline = batchPipeline;
    }

    @Override public String id() { return "aigu"; }
    @Override public String name() { return "艾古形态"; }
    @Override public String benchmarkCode() { return "SH000906"; }

    @Override public TradingStrategy createStrategy() {
        return new AiguStrategy(params, timing, klineStore);
    }
    @Override public double singleMaxPct() { return params.singleMaxPct(); }
    @Override public double cashBufferPct() { return params.cashBufferPct(); }
    @Override public boolean contrarian() { return false; }
    @Override public PortfolioManager.PyramidParams pyramid() { return params.pyramid(); }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        // 形态信号按日刷新 — 候选池综合分只作预排序, 持仓股每日重评供出场规则用
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline)
            .withHeldDailyScoring(false);
    }
}
