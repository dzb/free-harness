package com.jujin.harness.strategy.value;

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
import com.jujin.harness.market.service.SectorRSService;
import com.jujin.freeway.ioc.annotation.Inject;

/** Built-in value strategy contribution. */
public final class ValuePlugin implements StrategyProvider {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;
    private final SectorRSService sectorRSService;

    public ValuePlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                       KLineStore klineStore, FundamentalsStore finDataStore,
                       SectorHeatService sectorHeatService,
                       BatchFactorPipeline batchPipeline, SectorRSService sectorRSService) {
        this(stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService, batchPipeline, sectorRSService, null);
    }

    @Inject
    public ValuePlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                       KLineStore klineStore, FundamentalsStore finDataStore,
                       SectorHeatService sectorHeatService,
                       BatchFactorPipeline batchPipeline, SectorRSService sectorRSService,
                          com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this.industryHistory = industryHistory;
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
        // 参数按 run 读取：标定窗口会改 value.* 系统属性，注入期快照会让
        // 每一格都拿到同一套参数（审计 2026-12-05 #12）。
        return new ValueStrategy(ValueParams.defaults(), sectorRSService, klineStore);
    }
    @Override public double singleMaxPct() { return ValueParams.defaults().trade().singleMaxPct(); }
    @Override public double cashBufferPct() { return ValueParams.defaults().trade().cashBufferPct(); }
    @Override public boolean contrarian() { return true; }
    @Override public BacktestPortfolio.PyramidParams pyramid() {
        // 垒砖模型（-Dvalue.model=brick）: 关闭 -8%/峰值回撤类止损止盈 —
        // 逆向价值的出场只由"估值回归/基本面恶化/价值陷阱"驱动，不因峰值回撤被赶下车。
        if ("brick".equalsIgnoreCase(com.jujin.harness.market.CalibrationSettings.str("value.model", ""))
                && "1".equals(com.jujin.harness.market.CalibrationSettings.str("value.noTrailing", "0"))) {
            return new BacktestPortfolio.PyramidParams(1, 1.0, 5, 4, 0.001,
                1.0, 0.95, 0.99, 0.0);
        }
        return ValueParams.defaults().trade().pyramid();
    }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        // VALUE 基本面低频，默认不按日重算持仓分，避免一日评分噪音触发换股
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline,
            null, null, null, java.util.Map.of(), industryHistory)
            .withHeldDailyScoring(false);
    }
}