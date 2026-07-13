package com.jujin.agent.backtest;

import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.StockFactors;
import com.jujin.agent.strategy.Factor;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 评分驱动信号源 — 基于 {@link FactorEngine} 多因子模型生成选股信号。
 *
 * <p>内在组合一个 TradingStrategy 和全量多因子评分能力，
 * 在每个交易日：全量评分 → 策略评估 → 输出操作指令。
 *
 * <p>FillModel（次日开盘成交）由 {@link BacktestEngine} 管理，
 * 与本类无关。
 */
public final class ScoringSignalProvider implements SignalProvider {

    private static final Logger LOG = LoggerFactory.getLogger(ScoringSignalProvider.class);

    private final TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KlineStore klineStore;
    private final FundamentalsCache fundamentalsCache;

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private LocalDate scoreCacheDate;
    private List<StockScore> scoreCache;

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KlineStore klineStore,
                                  FundamentalsCache fundamentalsCache) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.fundamentalsCache = fundamentalsCache;
    }

    public ScoringSignalProvider withRefreshInterval(int days) {
        this.scoreRefreshInterval = days;
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        return new ScoringSignalProvider(strategy, stockInfoIndex,
            factorEngine, klineStore, fundamentalsCache);
    }

    /** 返回关联的策略定义。 */
    public StrategyDef definition() { return strategy.definition(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        List<StockScore> ranked;
        if (scoreCacheDate == null || tradingDaysBetween(scoreCacheDate, date) >= scoreRefreshInterval) {
            ranked = computeScoresAsOf(date);
            scoreCacheDate = date;
            scoreCache = ranked;
        } else {
            ranked = scoreCache;
        }

        return strategy.evaluate(date, snapshot, holdings, availableCash, ranked);
    }

    private static int tradingDaysBetween(LocalDate from, LocalDate to) {
        int count = 0;
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }

    // ═══════════════════════════════════════════════════════════════
    // 评分（多因子引擎统一入口）
    // ═══════════════════════════════════════════════════════════════

    private List<StockScore> computeScoresAsOf(LocalDate asOf) {
        var codes = stockInfoIndex.allCnCodes();
        var def = strategy.definition();
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        for (String code : codes) {
            try {
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) continue;
                // ST过滤：仅当 asOf 在近期（60天内）才信任当前名称
                // 历史回测中无法获知历史ST状态，交由质量闸门（factors.available >= 3）过滤
                if (asOf.isAfter(LocalDate.now().minusDays(60))
                    && UniverseFilter.isStStock(identity.name())) continue;
                var sid = identity;
                StockFactors factors = factorEngine.compute(sid, asOf);

                // 质量闸门
                if (factors.available() < 3) continue;

                double custom = def.score(factors);

                double tech = factors.get(Factor.MOMENTUM);
                double fund = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
                    Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
                double sent = factors.get(Factor.SENTIMENT);
                double flow = factors.get(Factor.FLOW);

                double vs = StrategyDef.VALUE.score(factors);
                double ms = StrategyDef.MOMENTUM.score(factors);
                double gs = StrategyDef.GARP.score(factors);
                double valScore = cheapness(factors);

                var ss = new StockScore(code, identity.name(),
                    "", tech, fund, sent, flow, vs, ms, gs, valScore);
                scored.add(new AbstractMap.SimpleImmutableEntry<>(ss, custom));
            } catch (Exception e) { /* skip */ }
        }

        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());

        if (LOG.isInfoEnabled() && !scored.isEmpty()) {
            String top = scored.stream().limit(10)
                .map(en -> String.format("%s(%s)=%.1f", en.getKey().code(),
                    en.getKey().name(), en.getValue()))
                .collect(Collectors.joining(", "));
            LOG.info("选股@{} 策略[{}] 全市场{}只评分完成, Top10(综合分): {}",
                asOf, def.id(), scored.size(), top);
        }

        return scored.stream().map(Map.Entry::getKey).toList();
    }

    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        for (var x : fs) s += f.get(x);
        return s / fs.length;
    }

    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
    }
}
