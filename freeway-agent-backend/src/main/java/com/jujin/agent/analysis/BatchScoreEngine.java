package com.jujin.agent.analysis;

import com.jujin.agent.data.*;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.indicator.TechnicalSummary;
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

    // 风格权重: [技术, 基本面, 情绪, 资金流]
    // 价值/回测收益 20.9%夏普14.3 → 保持
    // 动量从 0.50→0.35→0.28: 回测显示纯技术极值胜率低，提高情绪权重作为动量确认信号
    // GARP/回测收益 20.4%夏普9.0 → 保持
    private static final double[] W_VALUE     = {0.10, 0.60, 0.10, 0.20};
    private static final double[] W_MOMENTUM  = {0.28, 0.20, 0.32, 0.20};
    private static final double[] W_GARP      = {0.30, 0.40, 0.15, 0.15};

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
        double valueScore    = weighted(W_VALUE,     tech, fund, sent, flow);
        double momentumScore = Math.min(100, weighted(W_MOMENTUM,  tech, fund, sent, flow)
            * (1 + sectorHeat * 2.0));
        double garpScore     = weighted(W_GARP,      tech, fund, sent, flow);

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
        if (bars == null || bars.size() < 20) return 30; // 数据不足

        var ts = TechnicalSummary.compute(bars);
        if (ts == null) return 30;

        double score = 50;

        // 1. 趋势排列 (最多 ±30)
        if (ts.maAlignment() != null) {
            if (ts.maAlignment().contains("多头")) score += 20;
            else if (ts.maAlignment().contains("空头")) score -= 15;
            else score += 5;
        }

        // 2. 短期动量 (最多 ±15 — 降低追高奖励)
        if (ts.chg5d() != null) {
            double c = ts.chg5d().doubleValue();
            if (c > 5) score += 8;           // 降低追高奖励
            else if (c > 2) score += 6;
            else if (c > 0) score += 3;
            else if (c < -5) score -= 10;
            else if (c < -2) score -= 5;
        }
        if (ts.chg20d() != null) {
            double c = ts.chg20d().doubleValue();
            if (c > 10) score += 8;
            else if (c > 5) score += 4;
            else if (c > 0) score += 2;
            else if (c < -10) score -= 8;
            else if (c < -5) score -= 3;
        }

        // 3. MACD 信号 (最多 ±10)
        if (ts.macdSignal() != null) {
            if (ts.macdSignal().contains("金叉")) score += 10;
            else if (ts.macdSignal().contains("多头持续")) score += 4;
            else if (ts.macdSignal().contains("死叉")) score -= 8;
            else if (ts.macdSignal().contains("空头持续")) score -= 3;
        }

        // 4. RSI 位置 — 回测显示超买(>70)是反转信号，改扣分
        if (ts.rsi14() != null) {
            double r = ts.rsi14().doubleValue();
            if (r > 55 && r <= 70) score += 6;   // 强势合理区
            else if (r > 70) score -= 8;          // ← 超买=过热风险，改扣分
            else if (r > 45) score += 3;
            else if (r < 25) score += 5;           // 超卖回升机会
            else if (r < 30) score -= 2;
        }

        // 5. 量价关系 (最多 ±12)
        if (ts.volDivergence() != null) {
            if (ts.volDivergence().contains("顶背离")) score -= 15;  // 加重惩罚
            else if (ts.volDivergence().contains("底背离")) score += 8;
        }
        if (ts.volRatio() != null) {
            double vr = ts.volRatio().doubleValue();
            if (vr > 2.0) score += 3;            // 降低放量奖励
            else if (vr > 1.2) score += 2;
            else if (vr < 0.5) score -= 3;
        }

        // 6. 布林带位置 (最多 ±8)
        if (ts.bollPosition() != null) {
            if (ts.bollPosition().contains("下轨")) score += 6;
            else if (ts.bollPosition().contains("中轨上方")) score += 3;
            else if (ts.bollPosition().contains("上轨")) score -= 8;  // 加重惩罚
        }

        // 7. 过热扣减: 多头+金叉+放量 同时出现→过热信号
        int hotSignals = 0;
        if (ts.maAlignment() != null && ts.maAlignment().contains("多头")) hotSignals++;
        if (ts.macdSignal() != null && ts.macdSignal().contains("金叉")) hotSignals++;
        if (ts.volRatio() != null && ts.volRatio().doubleValue() > 1.5) hotSignals++;
        if (ts.chg5d() != null && ts.chg5d().doubleValue() > 5) hotSignals++;
        if (hotSignals >= 3) score -= 10;

        return clamp(score);
    }

    // ═══════════════════════════════════════════════════════════════
    // 基本面评分 (0-100, 基准 50)
    // ═══════════════════════════════════════════════════════════════

    double scoreFundamental(StockIdentity stock) {
        String cached = fundamentalsCache.query(stock.code(), LocalDate.now());
        if (cached == null || cached.isBlank()) return 40; // 无数据，中性偏低

        double score = 50;
        double roe = extractDouble(cached, "ROE:");
        double netProfit = extractDouble(cached, "净利:");
        double revenue = extractDouble(cached, "营收:");

        // ROE (%) — 盈利质量核心指标 (最多 ±25)
        if (roe > 20) score += 25;
        else if (roe > 15) score += 18;
        else if (roe > 10) score += 10;
        else if (roe > 5) score += 3;
        else if (roe > 0) score -= 5;
        else score -= 15;

        // 净利润 (亿) (最多 ±15)
        double netYi = netProfit / 100_000_000;
        if (netYi > 100) score += 15;
        else if (netYi > 20) score += 10;
        else if (netYi > 5) score += 5;
        else if (netYi > 0) score += 1;
        else score -= 10;

        // 营收 (亿) (最多 +8)
        double revYi = revenue / 100_000_000;
        if (revYi > 1000) score += 8;
        else if (revYi > 100) score += 5;
        else if (revYi > 10) score += 2;

        return clamp(score);
    }

    // ═══════════════════════════════════════════════════════════════
    // 情绪评分 (0-100, 基准 50)
    // ═══════════════════════════════════════════════════════════════

    double scoreSentiment(StockIdentity stock) {
        var news = newsCache.query(stock.code(), LocalDate.now());
        if (news == null || news.isEmpty()) return 50; // 无新闻 = 中性

        double score = 50;
        int total = news.size();
        int positive = 0, negative = 0;

        for (String item : news) {
            String lower = item.toLowerCase();
            if (containsAny(lower, "涨停", "大涨", "突破", "利好", "增长", "盈利", "中标", "合同", "创新高"))
                positive++;
            if (containsAny(lower, "跌停", "大跌", "亏损", "利空", "减持", "违规", "处罚", "立案", "风险"))
                negative++;
        }

        // 新闻热度
        if (total >= 10) score += 15;
        else if (total >= 5) score += 10;
        else if (total >= 2) score += 5;

        // 情感倾向
        double posRatio = total > 0 ? (double) positive / total : 0;
        double negRatio = total > 0 ? (double) negative / total : 0;
        if (posRatio > 0.5) score += 20;
        else if (posRatio > 0.3) score += 10;
        else if (posRatio > 0.1) score += 3;

        if (negRatio > 0.3) score -= 15;
        else if (negRatio > 0.1) score -= 5;

        return clamp(score);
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

    private static double weighted(double[] w, double t, double f, double s, double fl) {
        return clamp(t * w[0] + f * w[1] + s * w[2] + fl * w[3]);
    }

    private static double extractDouble(String text, String prefix) {
        if (text == null) return 0;
        int idx = text.indexOf(prefix);
        if (idx < 0) return 0;
        int start = idx + prefix.length();
        while (start < text.length() && (text.charAt(start) == ' ' || text.charAt(start) == ':'))
            start++;
        var sb = new StringBuilder();
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isDigit(c) || c == '.' || c == '-') sb.append(c);
            else break;
        }
        try { return Double.parseDouble(sb.toString()); }
        catch (NumberFormatException e) { return 0; }
    }

    private static boolean containsAny(String text, String... keywords) {
        for (var kw : keywords) {
            if (text.contains(kw)) return true;
        }
        return false;
    }

    private static double round(double v) {
        return new BigDecimal(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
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
