package com.jujin.harness.strategy.momentum;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.strategy.policy.TradingStrategy;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

/** Built-in momentum strategy contribution. */
public final class MomentumPlugin implements StrategyProvider {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;

    private final MomentumParams params = MomentumParams.defaults();

    public MomentumPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                          KLineStore klineStore, FundamentalsStore finDataStore,
                          SectorHeatService sectorHeatService,
                          BatchFactorPipeline batchPipeline) {
        this(stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService, batchPipeline, null);
    }

    @Inject
    public MomentumPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                          KLineStore klineStore, FundamentalsStore finDataStore,
                          SectorHeatService sectorHeatService,
                          BatchFactorPipeline batchPipeline,
                          com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this.industryHistory = industryHistory;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.batchPipeline = batchPipeline;
    }

    @Override public String id() { return "momentum"; }
    @Override public String name() { return "动量型"; }
    @Override public String benchmarkCode() { return "SH000905"; }

    @Override public TradingStrategy createStrategy() { return new MomentumStrategy(params); }
    @Override public double singleMaxPct() { return params.trade().singleMaxPct(); }
    @Override public double cashBufferPct() { return params.trade().cashBufferPct(); }
    @Override public boolean contrarian() { return false; }
    @Override public BacktestPortfolio.PyramidParams pyramid() { return params.trade().pyramid(); }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline,
            null, null, null, java.util.Map.of(), industryHistory);
    }
}