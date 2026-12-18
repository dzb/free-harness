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
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;

    // 槽位结构定稿: maxSlots=12(2026-11-01 由 8 上调, 右尾分散实测), NEUTRAL 等比缩放 {5,3,3,3}→{12,10,12}
    // -Daigu.maxSlots 覆盖仅用于单变量扫描（默认=定稿值）。
    // 参数必须按 createStrategy 读取，不能是插件注入期快照——标定窗口用
    // System.setProperty 全局改旋钮，构造期缓存会让 aigu.* 标定对策略无效。
    private static TimingPolicy timingFor(int maxSlots) {
        return new TimingPolicy(
            TimingPolicy.TimingMode.NEUTRAL, new double[]{75, 50, 35, 0}, 0.25, 0.15,
            new int[]{4, 4, 5}, maxSlots);
    }

    public AiguPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                      KLineStore klineStore, FundamentalsStore finDataStore,
                      SectorHeatService sectorHeatService,
                      BatchFactorPipeline batchPipeline) {
        this(stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService, batchPipeline, null);
    }

    @Inject
    public AiguPlugin(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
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

    @Override public String id() { return "aigu"; }
    @Override public String name() { return "艾古形态"; }
    @Override public String benchmarkCode() { return "SH000906"; }

    @Override public TradingStrategy createStrategy() {
        var params = AiguTradeParams.defaults();
        int maxSlots = Integer.getInteger("aigu.maxSlots", 12);
        return new AiguEngine(AiguPolicy.production(params), timingFor(maxSlots), klineStore);
    }
    @Override public double singleMaxPct() { return AiguTradeParams.defaults().singleMaxPct(); }
    @Override public double cashBufferPct() { return AiguTradeParams.defaults().cashBufferPct(); }
    @Override public boolean contrarian() { return false; }
    @Override public BacktestPortfolio.PyramidParams pyramid() {
        return AiguTradeParams.defaults().pyramid();
    }

    @Override
    public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
        // 形态信号按日刷新；候选池综合分只作预排序。持仓出场用周度缓存分
        // （heldDailyScoring=false，避免回测每天重算全市场持仓因子）。
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline,
            null, null, null, java.util.Map.of(), industryHistory)
            .withHeldDailyScoring(false);
    }
}
