package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.runtime.ScoringSignalProvider;
import com.jujin.harness.strategy.runtime.StrategyDescriptor;
import com.jujin.harness.strategy.runtime.TimingPolicy;
import com.jujin.harness.strategy.runtime.TradingStrategy;
import com.jujin.harness.data.db.FinDataStore;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.data.service.SectorRSService;
import com.jujin.harness.strategy.SectorHeatService;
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
    // 槽位结构定稿: maxSlots=8, NEUTRAL 各档等比缩放 {5,3,3,3}→{8,5,5,5}
    private final TimingPolicy timing = new TimingPolicy(
        TimingPolicy.TimingMode.NEUTRAL, new double[]{75, 50, 35, 0}, 0.25, 0.15, new int[]{4, 4, 5}, 8);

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
