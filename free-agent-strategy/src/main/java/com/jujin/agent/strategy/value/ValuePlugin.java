package com.jujin.agent.strategy.value;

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
import com.jujin.agent.data.service.SectorRSService;
import com.jujin.freeway.ioc.annotation.Inject;

/** Built-in value strategy contribution. */
public final class ValuePlugin implements StrategyPlugin, StrategyDescriptor {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;
    private final SectorRSService sectorRSService;

    private final ValueParams params = ValueParams.defaults();

    @Inject
    public ValuePlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                       KlineStore klineStore, FinDataStore finDataStore,
                       SectorHeatService sectorHeatService,
                       BatchFactorPipeline batchPipeline, SectorRSService sectorRSService) {
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.batchPipeline = batchPipeline;
        this.sectorRSService = sectorRSService;
    }

    @Override public String id() { return "value"; }
    @Override public String name() { return "价值型"; }
    @Override public String benchmarkCode() { return "SH000906"; }

    @Override public String strategyId() { return id(); }
    @Override public TradingStrategy createStrategy() {
        return new ValueStrategy(params, sectorRSService);
    }
    @Override public double singleMaxPct() { return params.trade().singleMaxPct(); }
    @Override public double cashBufferPct() { return params.trade().cashBufferPct(); }
    @Override public boolean contrarian() { return true; }
    @Override public PortfolioManager.PyramidParams pyramid() { return params.trade().pyramid(); }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        // VALUE 基本面低频，默认不按日重算持仓分，避免一日评分噪音触发换股
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline)
            .withHeldDailyScoring(false);
    }

    @Override
    public BacktestPlan create(BacktestConfig config, MarketDataAccess marketData) {
        return BacktestPlans.scored(config, this);
    }
}