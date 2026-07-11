package com.jujin.agent.analysis;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.analysis.trade.Order;
import com.jujin.agent.analysis.trade.TradingStrategy;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 评分驱动信号源 — 组合回测的核心。
 *
 * <p>内在组合一个 TradingStrategy 和全量评分能力，
 * 在每个交易日：全量评分 → 策略评估 → 输出操作指令。
 */
public final class ScoringSignalProvider implements SignalProvider {

    private final TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FundamentalsCache fundamentalsCache;
    private final NewsCache newsCache;
    private final SectorHeatService sectorHeatService;

    /** 进程级 K 线缓存 — 并行校准期间所有线程共享。 */
    private static final ConcurrentHashMap<String, List<KLineBar>> klineCache = new ConcurrentHashMap<>();
    // (code, asOf) → fundamentals 缓存
    private final Map<String, Map<LocalDate, String>> fundCache = new HashMap<>();
    // (code, asOf) → news 缓存
    private final Map<String, Map<LocalDate, List<String>>> newsCacheMap = new HashMap<>();

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 权重覆盖（校准期间使用），null 则使用策略默认权重 */
    private volatile double[] overrideWeights;

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private LocalDate scoreCacheDate;
    private List<StockScore> scoreCache;

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  KlineStore klineStore, FundamentalsCache fundamentalsCache,
                                  NewsCache newsCache, SectorHeatService sectorHeatService) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.fundamentalsCache = fundamentalsCache;
        this.newsCache = newsCache;
        this.sectorHeatService = sectorHeatService;
    }

    public ScoringSignalProvider withRefreshInterval(int days) {
        this.scoreRefreshInterval = days;
        return this;
    }

    /** 设置权重覆盖（校准期间使用）。修改自身并返回 this。 */
    public ScoringSignalProvider withOverride(StrategyDef.Override def) {
        this.overrideWeights = def.weights();
        return this;
    }

    /** 创建新实例 — K 线缓存由静态 ConcurrentHashMap 共享，无需显式复制。 */
    public ScoringSignalProvider freshCopy() {
        return new ScoringSignalProvider(strategy, stockInfoIndex,
            klineStore, fundamentalsCache, newsCache, sectorHeatService);
    }

    /** 返回关联的策略定义。 */
    public StrategyDef definition() { return strategy.definition(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        // 评分缓存：只在必要时刷新（每 N 个交易日或首次）
        List<StockScore> ranked;
        if (scoreCacheDate == null || tradingDaysBetween(scoreCacheDate, date) >= scoreRefreshInterval) {
            ranked = computeScoresAsOf(date);
            scoreCacheDate = date;
            scoreCache = ranked;
        } else {
            ranked = scoreCache;
        }

        // 委托策略决策
        return strategy.evaluate(date, snapshot, holdings, availableCash, ranked);
    }

    /** 估算两个日期之间的交易日数（简化：按日历日 × 0.7）。 */
    private static int tradingDaysBetween(LocalDate from, LocalDate to) {
        long days = java.time.temporal.ChronoUnit.DAYS.between(from, to);
        return (int) (days * 0.7);
    }

    // ═══════════════════════════════════════════════════════════════
    // 评分（复用 BatchScoreEngine 的逻辑，但用 point-in-time 数据）
    // ═══════════════════════════════════════════════════════════════

    private List<StockScore> computeScoresAsOf(LocalDate asOf) {
        var codes = stockInfoIndex.allCnCodes();
        var def = strategy.definition();
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        for (String code : codes) {
            try {
                double tech = computeTechScore(code, asOf);
                double fund = computeFundScore(code, asOf);
                double sent = computeSentScore(code, asOf);
                double flow = 50;
                var identity = stockInfoIndex.getIdentity(code);

                double custom = overrideWeights != null
                    ? weighted(overrideWeights, tech, fund, sent, flow)
                    : def.composite(tech, fund, sent, flow);
                double vs = StrategyDef.VALUE.composite(tech, fund, sent, flow);
                double ms = StrategyDef.MOMENTUM.composite(tech, fund, sent, flow);
                double gs = StrategyDef.GARP.composite(tech, fund, sent, flow);

                var ss = new StockScore(code, identity != null ? identity.name() : "",
                    "", tech, fund, sent, flow, vs, ms, gs);
                scored.add(new AbstractMap.SimpleImmutableEntry<>(ss, custom));
            } catch (Exception e) { /* skip */ }
        }

        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());
        return scored.stream().map(Map.Entry::getKey).toList();
    }

    private double computeTechScore(String code, LocalDate asOf) {
        var key = code;
        var bars = klineCache.get(key);
        if (bars == null) {
            bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                asOf.minusDays(300), asOf);
            if (bars != null) klineCache.put(key, bars);
        }
        return TechScoreUtil.scoreTechnical(sliceTo(bars, asOf));
    }

    private double computeFundScore(String code, LocalDate asOf) {
        var bc = fundCache.computeIfAbsent(code, k -> new HashMap<>());
        var val = bc.computeIfAbsent(asOf, d -> fundamentalsCache.query(code, d));
        return ScoreUtils.scoreFundamental(val);
    }

    private double computeSentScore(String code, LocalDate asOf) {
        var bc = newsCacheMap.computeIfAbsent(code, k -> new HashMap<>());
        var val = bc.computeIfAbsent(asOf, d -> newsCache.query(code, d));
        return ScoreUtils.scoreSentiment(val);
    }

    private static List<KLineBar> sliceTo(List<KLineBar> bars, LocalDate asOf) {
        if (bars == null || bars.isEmpty()) return List.of();
        int hi = -1;
        for (int i = bars.size() - 1; i >= 0; i--) {
            if (!bars.get(i).date().isAfter(asOf)) { hi = i; break; }
        }
        if (hi < 0) return List.of();
        int lo = Math.max(0, hi - 250);
        return bars.subList(lo, hi + 1);
    }

    private static double weighted(double[] w, double t, double f, double s, double fl) {
        return Math.max(0, Math.min(100, t * w[0] + f * w[1] + s * w[2] + fl * w[3]));
    }
}
