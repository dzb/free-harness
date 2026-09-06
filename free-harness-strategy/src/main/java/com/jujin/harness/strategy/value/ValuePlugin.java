package com.jujin.harness.strategy.value;

import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.strategy.runtime.ScoringSignalProvider;
import com.jujin.harness.strategy.runtime.StrategyDescriptor;
import com.jujin.harness.strategy.runtime.TradingStrategy;
import com.jujin.harness.data.db.FinDataStore;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.data.service.SectorRSService;
import com.jujin.freeway.ioc.annotation.Inject;

/** Built-in value strategy contribution. */
public final class ValuePlugin implements StrategyDescriptor {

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
}