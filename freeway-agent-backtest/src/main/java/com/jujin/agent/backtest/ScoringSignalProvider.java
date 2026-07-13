package com.jujin.agent.analysis;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.analysis.trade.Order;
import com.jujin.agent.analysis.trade.TradingStrategy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 评分驱动信号源 — 组合回测的核心。
 *
 * <p>基于 {@link FactorEngine} 的多因子客观评分 + {@link StrategyDef#score(StockFactors)}
 * 风格加权，作为唯一的评分入口。不再维护独立的 4 维评分路径。
 */
public final class ScoringSignalProvider implements SignalProvider {

    private final TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private LocalDate scoreCacheDate;
    private List<StockScore> scoreCache;

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
    }

    public ScoringSignalProvider withRefreshInterval(int days) {
        this.scoreRefreshInterval = days;
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        return new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine);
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

    /** 估算两个日期之间的交易日数（简化：按日历日 × 0.7）。 */
    private static int tradingDaysBetween(LocalDate from, LocalDate to) {
        long days = java.time.temporal.ChronoUnit.DAYS.between(from, to);
        return (int) (days * 0.7);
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
                var sid = identity != null ? identity
                    : new StockIdentity(code, "", Market.CN);
                StockFactors factors = factorEngine.compute(sid, asOf);

                // 统一综合分 = 策略因子加权
                double custom = def.score(factors);

                // 字段分（供下游策略/诊断消费）
                double tech = factors.get(Factor.MOMENTUM);
                double fund = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
                    Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
                double sent = factors.get(Factor.SENTIMENT);
                double flow = factors.get(Factor.FLOW);

                double vs = StrategyDef.VALUE.score(factors);
                double ms = StrategyDef.MOMENTUM.score(factors);
                double gs = StrategyDef.GARP.score(factors);
                double valScore = cheapness(factors);

                var ss = new StockScore(code, identity != null ? identity.name() : "",
                    "", tech, fund, sent, flow, vs, ms, gs, valScore);
                scored.add(new AbstractMap.SimpleImmutableEntry<>(ss, custom));
            } catch (Exception e) { /* skip */ }
        }

        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());
        return scored.stream().map(Map.Entry::getKey).toList();
    }

    /** 多因子均值（用于 fundamentalScore 等聚合字段）。 */
    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        for (var x : fs) s += f.get(x);
        return s / fs.length;
    }

    /** 便宜度 0-100: PE/PB 强度越低(越便宜)→分越高。缺数据跳过。 */
    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
    }
}
