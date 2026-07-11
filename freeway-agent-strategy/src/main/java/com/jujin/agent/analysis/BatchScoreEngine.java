package com.jujin.agent.analysis;

import com.jujin.agent.data.*;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 全量A股量化评分引擎 — 无 LLM，基于本地缓存数据对每只股票打分。
 *
 * <h3>评分架构</h3>
 *
 * <pre>
 *  四维基础分 (0-100)            风格综合分 (0-100)
 *  ┌──────────────┐            ┌──────────────┐
 *  │  techScore   │            │  valueScore  │ ← 基本面×0.60 + 资金流×0.20 + 技术×0.10 + 情绪×0.10
 *  │  fundamental │ ──权重→    │  momentum    │ ← 技术×0.50 + 情绪×0.20 + 资金流×0.20 + 基本面×0.10
 *  │  sentiment   │            │  growthScore │ ← 基本面×0.45 + 技术×0.25 + 情绪×0.15 + 资金流×0.15
 *  │  flowScore   │            │  garpScore   │ ← 基本面×0.40 + 技术×0.30 + 资金流×0.15 + 情绪×0.15
 *  └──────────────┘            └──────────────┘
 * </pre>
 *
 * <h3>评分基准</h3>
 *
 * <b>技术面 (techScore) — 基准 50</b>
 * <pre>
 *   趋势排列: 多头排列 +30 | 空头排列 -15 | 金叉 +5
 *   5日涨跌: >+5% +15 | >+2% +8 | >0 +3 | <-5% -10 | <-2% -5
 *   20日涨跌: >+10% +10 | >+5% +5 | >0 +2 | <-10% -8 | <-5% -3
 *   MACD: 金叉 +12 | 多头持续 +5 | 死叉 -8 | 空头持续 -3
 *   RSI: >55 +8 | >45 +3 | <25 +3 | <30 -2 | >70 +5
 *   量价: 底背离 +8 | 顶背离 -10
 *   放量比>2x +5 | >1.2x +2 | <0.5x -3
 *   布林: 下轨 +5 | 中轨上方 +3 | 上轨 -3
 * </pre>
 *
 * <b>基本面 (fundamentalScore) — 基准 50</b>
 * <pre>
 *   ROE: >20% +25 | >15% +18 | >10% +10 | >5% +3 | >0 -5 | ≤0 -15
 *   净利: >100亿 +15 | >20亿 +10 | >5亿 +5 | >0 +1 | ≤0 -10
 *   营收: >1000亿 +8 | >100亿 +5 | >10亿 +2
 *   无数据: +0 (中性 50 → 纯技术形态股)
 * </pre>
 *
 * <b>情绪 (sentimentScore) — 基准 50</b>
 * <pre>
 *   新闻量: ≥10条 +15 | ≥5条 +10 | ≥2条 +5
 *   积极比>50% +20 | >30% +10 | >10% +3
 *   消极比>30% -15 | >10% -5
 *   无新闻: +0 (中性 50 → 关注度低不惩罚)
 * </pre>
 *
 * <b>资金流 (flowScore) — 基准 50</b>
 * <pre>
 *   目前恒为 50。接入 FundFlowCache 后:
 *   主力净流入 +20 | 小幅流入 +5 | 流出 -10
 *   北向资金: 净买入 +10 | 净卖出 -5
 * </pre>
 *
 * <h3>风格权重矩阵</h3>
 * <pre>
 *              技术   基本面   情绪   资金流
 *   价值型     0.10   0.60    0.10   0.20   ← 关注低估值、高ROE、稳定盈利
 *   动量型     0.50   0.10    0.20   0.20   ← 关注趋势强度、量价关系
 *   GARP       0.30   0.40    0.15   0.15   ← 以合理价格买成长（成长与价值平衡）
 * </pre>
 */
public final class BatchScoreEngine {

    private static final Logger LOG = LoggerFactory.getLogger(BatchScoreEngine.class);

    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FundamentalsCache fundamentalsCache;
    private final NewsCache newsCache;
    private final FundFlowCache fundFlowCache;
    private final SectorHeatService sectorHeatService;

    // 风格权重统一在 StrategyDef 中定义（评分+回测共用同一份）

    @Inject
    public BatchScoreEngine(
            StockInfoIndex stockInfoIndex,
            KlineStore klineStore,
            FundamentalsCache fundamentalsCache,
            NewsCache newsCache,
            FundFlowCache fundFlowCache,
            SectorHeatService sectorHeatService) {
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.fundamentalsCache = fundamentalsCache;
        this.newsCache = newsCache;
        this.fundFlowCache = fundFlowCache;
        this.sectorHeatService = sectorHeatService;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 为全量 CN 股票评分。
     *
     * @param maxStocks 最多返回多少只（0 = 全部）
     * @param strategy  排序策略: "value"|"momentum"|"growth"|"garp"|null(默认value)
     */
    public List<StockScore> scoreAll(int maxStocks, String strategy) {
        var all = stockInfoIndex.allCnCodes();
        LOG.info("Scoring {} CN stocks, strategy={}...", all.size(), strategy);

        long start = System.currentTimeMillis();
        var results = new ArrayList<StockScore>(all.size());
        int failed = 0;

        for (String code : all) {
            try {
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) continue;
                var score = scoreStock(identity);
                if (score != null) results.add(score);
            } catch (Exception e) {
                failed++;
                if (failed <= 5) LOG.debug("Score failed for {}: {}", code, e.getMessage());
            }
        }

        // 按指定策略的综合分排序
        results.sort((a, b) -> Double.compare(b.compositeFor(strategy), a.compositeFor(strategy)));

        if (maxStocks > 0 && results.size() > maxStocks)
            results = new ArrayList<>(results.subList(0, maxStocks));

        long elapsed = System.currentTimeMillis() - start;
        LOG.info("Scored {} stocks ({} failed) in {}ms", results.size(), failed, elapsed);
        return results;
    }

    /** 兼容旧调用 — 默认按价值型排序。 */
    public List<StockScore> scoreAll(int maxStocks) {
        return scoreAll(maxStocks, "value");
    }

    /** 单只股票评分。返回 null 表示数据不足以评分。 */
    public StockScore scoreStock(StockIdentity stock) {
        var info = stockInfoIndex.getCore(stock);
        String industry = info != null ? info.area() : "";

        double tech = scoreTechnical(stock);
        double fund = scoreFundamental(stock);
        double sent = scoreSentiment(stock);
        double flow = scoreFlow(stock);

        // 板块热度加权: 动量评分乘 (1 + sectorHeat * 2.0)
        double sectorHeat = sectorHeatService.getStockSectorHeat(stock.code());
        double sectorRank = sectorHeatService.getStockSectorRank(stock.code());

        // 三种风格综合分
        double valueScore    = StrategyDef.VALUE.composite(tech, fund, sent, flow);
        double momentumScore = Math.min(100, StrategyDef.MOMENTUM.composite(tech, fund, sent, flow)
            * (1 + sectorHeat * 2.0));
        double garpScore     = StrategyDef.GARP.composite(tech, fund, sent, flow);

        return new StockScore(
            stock.code(), stock.name(), industry,
            round(tech), round(fund), round(sent), round(flow),
            round(valueScore), round(momentumScore), round(garpScore));
    }

    // ═══════════════════════════════════════════════════════════════
    // 技术面评分 (0-100, 基准 50)
    // ═══════════════════════════════════════════════════════════════

    double scoreTechnical(StockIdentity stock) {
        var bars = klineStore.query(stock.code(), Market.CN, KlineStore.Period.DAILY,
            LocalDate.now().minusDays(300), LocalDate.now());
        return TechScoreUtil.scoreTechnical(bars);
    }

    // ═══════════════════════════════════════════════════════════════
    // 基本面评分 (0-100, 基准 50)
    // ═══════════════════════════════════════════════════════════════

    double scoreFundamental(StockIdentity stock) {
        String cached = fundamentalsCache.query(stock.code(), LocalDate.now());
        return ScoreUtils.scoreFundamental(cached);
    }

    // ═══════════════════════════════════════════════════════════════
    // 情绪评分 (0-100, 基准 50)
    // ═══════════════════════════════════════════════════════════════

    double scoreSentiment(StockIdentity stock) {
        var news = newsCache.query(stock.code(), LocalDate.now());
        return ScoreUtils.scoreSentiment(news);
    }

    // ═══════════════════════════════════════════════════════════════
    // 资金流评分 (0-100, 基准 50)
    // ═══════════════════════════════════════════════════════════════

    double scoreFlow(StockIdentity stock) {
        // TODO: 解析 FundFlowCache 数据
        // 主力净流入 >0 → +20, 小幅流入 +5, 流出 -10
        // 北向资金净买入 >0 → +10
        return 50;
    }

    // ═══════════════════════════════════════════════════════════════
    // 工具方法
    // ═══════════════════════════════════════════════════════════════

    private static double round(double v) {
        return new BigDecimal(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }


    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /**
     * 一只股票的完整评分结果。
     *
     * <p>四个维度分 + 三种风格综合分，消费端按需排序。
     */
    public record StockScore(
            String code,
            String name,
            String industry,
            double techScore,
            double fundamentalScore,
            double sentimentScore,
            double flowScore,
            double valueScore,
            double momentumScore,
            double garpScore
    ) {
        /** 按策略名获取对应的综合分。 */
        public double compositeFor(String strategy) {
            if (strategy == null) return valueScore;
            return switch (strategy.toLowerCase()) {
                case "momentum" -> momentumScore;
                case "garp"     -> garpScore;
                default         -> valueScore;
            };
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", code);
            m.put("name", name);
            m.put("industry", industry);
            m.put("techScore", techScore);
            m.put("fundamentalScore", fundamentalScore);
            m.put("sentimentScore", sentimentScore);
            m.put("flowScore", flowScore);
            m.put("valueScore", valueScore);
            m.put("momentumScore", momentumScore);
            m.put("garpScore", garpScore);
            return m;
        }
    }
}
