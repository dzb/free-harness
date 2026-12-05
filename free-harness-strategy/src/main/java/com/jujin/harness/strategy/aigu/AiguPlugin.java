package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TimingPolicy.TimingMode;
import com.jujin.harness.strategy.policy.TradingStrategy;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

/** 艾古形态策略贡献 — 事件驱动, 与因子三策略并列。 */
public final class AiguPlugin implements StrategyProvider {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;

    private final AiguTradeParams params = AiguTradeParams.defaults();
    // 槽位结构定稿: maxSlots=12(2026-11-01 由 8 上调, 右尾分散实测), NEUTRAL 等比缩放 {5,3,3,3}→{12,10,12}
    // -Daigu.maxSlots 覆盖仅用于单变量扫描（默认=定稿值）
    private static final int MAX_SLOTS = Integer.getInteger("aigu.maxSlots", 12);
    private final TimingPolicy timing = new TimingPolicy(
        TimingPolicy.TimingMode.NEUTRAL, new double[]{75, 50, 35, 0}, 0.25, 0.15, new int[]{4, 4, 5}, MAX_SLOTS);

    @Inject
    public AiguPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                      KLineStore klineStore, FundamentalsStore finDataStore,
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
        return new AiguEngine(AiguPolicy.production(params), timing, klineStore);
    }
    @Override public double singleMaxPct() { return params.singleMaxPct(); }
    @Override public double cashBufferPct() { return params.cashBufferPct(); }
    @Override public boolean contrarian() { return false; }
    @Override public BacktestPortfolio.PyramidParams pyramid() { return params.pyramid(); }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        // 形态信号按日刷新；候选池综合分只作预排序。持仓出场用周度缓存分
        // （heldDailyScoring=false，避免回测每天重算全市场持仓因子）。
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline)
            .withHeldDailyScoring(false);
    }
}
