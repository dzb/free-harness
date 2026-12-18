package com.jujin.harness.strategy.aigu2;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;

/** 艾古2 策略贡献 — 框架原生（置信度排序 + 组合回撤风险预算）。 */
public final class Aigu2Plugin implements StrategyProvider {

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final BatchFactorPipeline batchPipeline;
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;

    // 与 AiguPlugin 同：标定窗口会改 aigu2.* 系统属性，参数必须按 run 读取。
    private static TimingPolicy timingFor(int holdCount) {
        return new TimingPolicy(
            TimingPolicy.TimingMode.NEUTRAL, new double[]{75, 50, 35, 0}, 0.25, 0.15,
            new int[]{4, 4, 5}, holdCount);
    }

    public Aigu2Plugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                       KLineStore klineStore, FundamentalsStore finDataStore,
                       SectorHeatService sectorHeatService,
                       BatchFactorPipeline batchPipeline) {
        this(stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService, batchPipeline, null);
    }

    @Inject
    public Aigu2Plugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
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

    @Override public String id() { return "aigu2"; }
    @Override public String name() { return "艾古2"; }
    @Override public String benchmarkCode() { return "SH000906"; }

    @Override public TradingStrategy createStrategy() {
        var params = Aigu2Params.defaults();
        return new com.jujin.harness.strategy.aigu.AiguEngine(
            com.jujin.harness.strategy.aigu.AiguPolicy.research(params),
            timingFor(params.holdCount()), klineStore);
    }
    @Override public double singleMaxPct() { return Aigu2Params.defaults().singleMaxPct(); }
    @Override public double cashBufferPct() { return Aigu2Params.defaults().cashBufferPct(); }
    @Override public boolean contrarian() { return false; }
    @Override public BacktestPortfolio.PyramidParams pyramid() {
        return Aigu2Params.defaults().pyramid();
    }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        // 持仓退出由框架否决驱动，不需要每日重算持仓因子分
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline,
            null, null, null, java.util.Map.of(), industryHistory)
            .withHeldDailyScoring(false);
    }
}
