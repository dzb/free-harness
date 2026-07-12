package com.jujin.agent.backtest;

import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.TechScoreUtil;
import com.jujin.agent.strategy.GrowthScoreUtil;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.ScoreUtils;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 评分驱动信号源 — 组合回测的核心。
 *
 * <p>内在组合一个 TradingStrategy 和全量评分能力，
 * 在每个交易日：全量评分 → 策略评估 → 输出操作指令。
 */
public final class ScoringSignalProvider implements SignalProvider {

    private static final Logger LOG = LoggerFactory.getLogger(ScoringSignalProvider.class);

    private final TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FundamentalsCache fundamentalsCache;
    private final NewsCache newsCache;
    private final SectorHeatService sectorHeatService;

    // (code, asOf) → fundamentals 缓存
    private final Map<String, Map<LocalDate, String>> fundCache = new HashMap<>();
    // (code, asOf) → news 缓存
    private final Map<String, Map<LocalDate, List<String>>> newsCacheMap = new HashMap<>();

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 权重覆盖（校准期间使用），null 则使用策略默认权重 */
    private volatile double[] overrideWeights;

    /** 择时阈值覆盖（校准期间使用），null 则使用策略默认阈值 */
    private volatile int[] overrideThresholds;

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

    /** 权重覆盖（校准期间）。修改自身并返回 this。 */
    public ScoringSignalProvider withOverride(StrategyDef.Override def) {
        this.overrideWeights = def.weights();
        return this;
    }

    /** 择时阈值覆盖（校准期间）。修改自身并返回 this。传播到 MomentumStrategy。 */
    public ScoringSignalProvider withThresholds(int t5, int t3, int t1) {
        this.overrideThresholds = new int[]{t5, t3, t1};
        if (strategy instanceof MomentumStrategy ms) {
            ms.setThresholds(t5, t3, t1);
        }
        return this;
    }

    /** 创建新实例同时继承阈值覆盖 — K 线缓存由静态 ConcurrentHashMap 共享。 */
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
                var identity = stockInfoIndex.getIdentity(code);
                String name = identity != null ? identity.name() : "";

                // 跳过 ST/*ST 不可交易标的
                if (isStStock(name)) continue;

                double tech = computeTechScore(code, asOf);
                double fund = computeFundScore(code, asOf);
                double sent = computeSentScore(code, asOf);
                double liq = computeLiquidityScore(code, asOf);
                double flow = liq;

                double custom = overrideWeights != null
                    ? weighted(overrideWeights, tech, fund, sent, flow)
                    : def.composite(tech, fund, sent, flow);
                double vs = StrategyDef.VALUE.composite(tech, fund, sent, flow);
                double ms = StrategyDef.MOMENTUM.composite(tech, fund, sent, flow);
                double gs = StrategyDef.GARP.composite(tech, fund, sent, flow);

                // GARP 专属: PEG/增长因子加分
                double pegBoost = computePegBoost(code, asOf);
                double gsAdjusted = Math.min(100, gs + pegBoost);

                var ss = new StockScore(code, identity != null ? identity.name() : "",
                    "", tech, fund, sent, flow, vs, ms, gsAdjusted);
                scored.add(new AbstractMap.SimpleImmutableEntry<>(ss, custom));
            } catch (Exception e) { /* skip */ }
        }

        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());

        // 选股日志：输出综合分 Top10 候选池（每次评分刷新时）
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

    private double computeTechScore(String code, LocalDate asOf) {
        var bars = KLineCacheManager.getOrLoad(code, klineStore, Market.CN, asOf, 300);
        return TechScoreUtil.scoreTechnical(sliceTo(bars, asOf));
    }

    private double computeFundScore(String code, LocalDate asOf) {
        var bc = fundCache.computeIfAbsent(code, k -> new HashMap<>());
        var val = bc.computeIfAbsent(asOf, d -> fundamentalsCache.query(code, d));
        return ScoreUtils.scoreFundamental(val);
    }

    private double computeLiquidityScore(String code, LocalDate asOf) {
        var bars = KLineCacheManager.getOrLoad(code, klineStore, Market.CN, asOf, 300);
        return ScoreUtils.scoreLiquidity(sliceTo(bars, asOf));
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

    /** GARP 专属: 用 PEG 和营收增长率给 garpScore 加/减分。 */
    private double computePegBoost(String code, LocalDate asOf) {
        try {
            var history = fundamentalsCache.queryHistory(code, asOf, 90, 5);
            if (history.size() < 2) return 0;
            // 最新季报 + 上年同期（索引 0=最新, 找 reportDate 差距 ~1 年的）
            String latest = formatFundLine(history.get(0));
            String prev = latest;
            for (int i = 1; i < history.size(); i++) {
                String cand = formatFundLine(history.get(i));
                // 粗略匹配: 距最新约 4 个季度的
                if (history.size() >= 5 && i == 4) { prev = cand; break; }
                if (i == history.size() - 1) prev = cand;
            }
            double price = getClosePrice(code, asOf);
            if (price <= 0) return 0;
            double pegScore = GrowthScoreUtil.scorePEG(price, latest, prev);
            double growthScore = GrowthScoreUtil.scoreEarningsGrowth(latest, prev);
            return (pegScore - 50) * 0.15 + (growthScore - 50) * 0.10;
        } catch (Exception e) { return 0; }
    }

    /** 将 JSONL 行转为 FundamentalsCache 同款格式化字符串。 */
    private static String formatFundLine(String json) {
        try {
            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            return "营收:" + obj.getBigDecimal("revenue") + "亿 净利:" + obj.getBigDecimal("netProfit")
                + "亿 ROE:" + obj.getBigDecimal("roe") + "% EPS:" + obj.getBigDecimal("eps");
        } catch (Exception e) { return ""; }
    }

    private double getClosePrice(String code, LocalDate asOf) {
        var bars = KLineCacheManager.getOrLoad(code, klineStore, Market.CN, asOf, 300);
        if (bars == null) return 0;
        for (int i = bars.size() - 1; i >= 0; i--) {
            if (!bars.get(i).date().isAfter(asOf)) return bars.get(i).close().doubleValue();
        }
        return 0;
    }

    /** 判断股票是否 ST/*ST/退市。 */
    private static boolean isStStock(String name) {
        if (name == null || name.isBlank()) return true;
        String u = name.toUpperCase().strip();
        return u.startsWith("*ST") || u.startsWith("ST")
            || u.startsWith("SST") || u.startsWith("S*ST")
            || u.startsWith("NST") || u.contains("退");
    }
}
