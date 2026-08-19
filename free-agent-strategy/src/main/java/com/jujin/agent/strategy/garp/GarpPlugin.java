package com.jujin.agent.strategy.garp;

import com.jujin.agent.backtest.BacktestConfig;
import com.jujin.agent.backtest.BacktestPlan;
import com.jujin.agent.backtest.MarketDataAccess;
import com.jujin.agent.backtest.PortfolioManager;
import com.jujin.agent.backtest.StrategyPlugin;
import com.jujin.agent.strategy.runtime.BacktestPlans;
import com.jujin.agent.strategy.runtime.ScoringSignalProvider;
import com.jujin.agent.strategy.runtime.StrategyDescriptor;
import com.jujin.agent.strategy.runtime.TradingStrategy;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.service.StockInfoIndex;
import com.jujin.agent.strategy.BatchFactorPipeline;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

/** Built-in GARP strategy contribution. */
public final class GarpPlugin implements StrategyPlugin, StrategyDescriptor {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;

    private final GarpParams params = GarpParams.defaults();

    @Inject
    public GarpPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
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

    @Override public String id() { return "garp"; }
    @Override public String name() { return "GARP"; }
    @Override public String benchmarkCode() { return "SH000906"; }

    @Override public String strategyId() { return id(); }
    @Override public TradingStrategy createStrategy() { return new GarpStrategy(params); }
    @Override public double singleMaxPct() { return params.trade().singleMaxPct(); }
    @Override public double cashBufferPct() { return params.trade().cashBufferPct(); }
    @Override public boolean contrarian() { return false; }
    @Override public PortfolioManager.PyramidParams pyramid() { return params.trade().pyramid(); }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline);
    }

    @Override
    public BacktestPlan create(BacktestConfig config, MarketDataAccess marketData) {
        return BacktestPlans.scored(config, this);
    }
}