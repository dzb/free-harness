package com.jujin.harness.profile;

import com.jujin.harness.data.Board;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.data.service.WatchlistStore;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.StockInfo;
import com.jujin.harness.profile.InvestorProfile.*;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 基于风格的股票推荐器 — 使用 StockInfo 真实分类数据替代代码前缀启发式。
 *
 * <p>推荐逻辑：
 * <ul>
 *   <li>价值投资：主板蓝筹、金融、消费、高分红行业
 *   <li>成长投资：创业板/科创板、科技/医药/新能源
 *   <li>趋势：活跃题材、创业板/科创板、强动量领涨
 * </ul>
 */
public final class StyleBasedStockPicker {

    private static final Logger LOG = LoggerFactory.getLogger(StyleBasedStockPicker.class);

    private final WatchlistStore watchlistStore;
    private final StockInfoIndex stockInfoIndex;

    @Inject
    public StyleBasedStockPicker(WatchlistStore watchlistStore, StockInfoIndex stockInfoIndex) {
        this.watchlistStore = watchlistStore;
        this.stockInfoIndex = stockInfoIndex;
    }

    /**
     * 推荐股票。
     *
     * @param profile 用户画像
     * @param market  市场
     * @param topN    返回 Top N 推荐
     * @return 推荐股票列表
     */
    public List<StockRecommendation> recommend(InvestorProfile profile, Market market, int topN) {
        if (profile == null) {
            LOG.warn("Null profile provided, returning empty recommendations");
            return Collections.emptyList();
        }

        Set<String> watchlist = watchlistStore.load(market);
        if (watchlist.isEmpty()) {
            LOG.warn("Empty watchlist for market {}, returning empty recommendations", market);
            return Collections.emptyList();
        }

        LOG.info("Recommending stocks for user {} with style {}, market {}, pool size: {}",
            profile.userId(), profile.style(), market, watchlist.size());

        List<StockRecommendation> candidates = watchlist.stream()
            .map(code -> evaluateStock(code, profile, market))
            .filter(rec -> rec.score() > 0)
            .sorted(Comparator.comparingDouble(StockRecommendation::score).reversed())
            .limit(topN)
            .collect(Collectors.toList());

        LOG.info("Generated {} recommendations for user {}", candidates.size(), profile.userId());
        return candidates;
    }

    /**
     * 评估单只股票 — 基于 StockInfo 真实分类数据。
     */
    private StockRecommendation evaluateStock(String code, InvestorProfile profile, Market market) {
        var info = stockInfoIndex != null ? stockInfoIndex.getCore(StockIdentity.of(code, market)) : null;
        String name = info != null ? info.name() : code;
        double score = calculateScore(info, profile);
        String reason = generateReason(info, profile);
        return new StockRecommendation(code, name, market, score, reason, profile.style());
    }

    /**
     * 计算综合评分（0-100）。
     */
    private double calculateScore(StockInfo info, InvestorProfile profile) {
        double styleScore = calculateStyleScore(info, profile.style());
        double riskScore = calculateRiskScore(info, profile.riskTolerance());
        double horizonScore = calculateHorizonScore(info, profile.horizon());
        return Math.max(0, Math.min(100, styleScore * 0.5 + riskScore * 0.3 + horizonScore * 0.2));
    }

    /**
     * 计算风格匹配分数 — 基于真实行业/板块/概念数据。
     */
    private double calculateStyleScore(StockInfo info, InvestmentStyle style) {
        if (info == null) return 50.0;
        String industry = info.industry() != null ? info.industry() : "";
        Board board = info.board();
        boolean hasConcepts = !info.conceptTags().isEmpty();
        var tags = info.conceptTags();

        return switch (style) {
            case VALUE -> {
                // 价值投资：主板蓝筹、金融、消费、高分红
                if (board == Board.MAIN) yield 80.0;
                if (matchesAny(industry, "银行", "保险", "证券")) yield 80.0;
                if (matchesAny(industry, "白酒", "食品", "家电")) yield 75.0;
                yield 50.0;
            }
            case GROWTH -> {
                // 成长投资：创业板/科创板、科技、医药、新能源
                if (board == Board.STAR) yield 85.0;
                if (board == Board.GEM) yield 80.0;
                if (matchesAny(industry, "半导体", "芯片", "软件", "计算机")) yield 85.0;
                if (matchesAny(industry, "医药", "医疗", "生物")) yield 80.0;
                if (hasConcepts && matchesAnyTag(tags, "新能源", "锂电池", "储能", "光伏")) yield 80.0;
                yield 50.0;
            }
            case TREND -> {
                // 趋势动量：活跃题材、创业板/科创板
                if (board == Board.GEM || board == Board.STAR) yield 78.0;
                if (hasConcepts) yield 70.0;
                yield 55.0;
            }
        };
    }

    /**
     * 计算风险匹配分数。
     */
    private double calculateRiskScore(StockInfo info, RiskTolerance risk) {
        if (info == null) return 60.0;
        Board board = info.board();

        return switch (risk) {
            case CONSERVATIVE -> {
                if (board == Board.MAIN) yield 80.0;
                if (board == Board.STAR || board == Board.GEM) yield 40.0;
                yield 60.0;
            }
            case AGGRESSIVE -> {
                if (board == Board.GEM || board == Board.STAR) yield 75.0;
                yield 60.0;
            }
            case BALANCED -> 60.0;
        };
    }

    /**
     * 计算期限匹配分数。
     */
    private double calculateHorizonScore(StockInfo info, InvestmentHorizon horizon) {
        if (info == null) return 60.0;
        String industry = info.industry() != null ? info.industry() : "";

        return switch (horizon) {
            case LONG_TERM -> {
                // 长期：偏好基本面稳健的行业
                if (matchesAny(industry, "银行", "白酒", "电力")) yield 80.0;
                if (info.board() == Board.MAIN) yield 75.0;
                yield 60.0;
            }
            case SHORT_TERM -> {
                // 短期：偏好高波动板块和热门概念
                if (info.board() == Board.GEM || info.board() == Board.STAR) yield 75.0;
                if (!info.conceptTags().isEmpty()) yield 70.0;
                yield 60.0;
            }
            case MEDIUM_TERM -> 60.0;
        };
    }

    /**
     * 生成推荐理由 — 基于真实分类数据。
     */
    private String generateReason(StockInfo info, InvestorProfile profile) {
        if (info == null) return "综合评分良好";
        List<String> reasons = new ArrayList<>();
        String industry = info.industry() != null ? info.industry() : "";

        switch (profile.style()) {
            case VALUE -> {
                if (info.board() == Board.MAIN && !industry.isBlank())
                    reasons.add(industry + "主板蓝筹，估值合理");
                if (matchesAny(industry, "银行", "保险"))
                    reasons.add("金融行业龙头，高分红率");
            }
            case GROWTH -> {
                if (info.board() == Board.STAR) reasons.add("科创板成长股");
                if (info.board() == Board.GEM) reasons.add("创业板高成长");
                if (!industry.isBlank()) reasons.add(industry + "赛道");
            }
            case TREND -> {
                if (info.board() == Board.GEM || info.board() == Board.STAR) reasons.add("高弹性动量板块");
                if (!industry.isBlank()) reasons.add(industry + "趋势活跃");
            }
        }

        if (profile.riskTolerance() == RiskTolerance.CONSERVATIVE && info.board() == Board.MAIN)
            reasons.add("适合保守型投资");

        return reasons.isEmpty() ? "综合评分良好" : String.join("；", reasons);
    }

    // ── 工具方法 ────────────────────────────────────────────

    private static boolean matchesAny(String text, String... keywords) {
        if (text == null || text.isBlank()) return false;
        for (var kw : keywords)
            if (text.contains(kw)) return true;
        return false;
    }

    private static boolean matchesAnyTag(List<String> tags, String... keywords) {
        for (var tag : tags)
            for (var kw : keywords)
                if (tag.contains(kw)) return true;
        return false;
    }

    // ═══════════════════════════════════════════════════════════════
    // 股票推荐结果
    // ═══════════════════════════════════════════════════════════════

    public record StockRecommendation(
        String code,              // 股票代码
        String name,              // 股票名称
        Market market,            // 市场
        double score,             // 综合评分 0-100
        String reason,            // 推荐理由
        InvestmentStyle style     // 匹配的投资风格
    ) implements Comparable<StockRecommendation> {
        @Override
        public int compareTo(StockRecommendation other) {
            return Double.compare(other.score, this.score);
        }
    }
}
