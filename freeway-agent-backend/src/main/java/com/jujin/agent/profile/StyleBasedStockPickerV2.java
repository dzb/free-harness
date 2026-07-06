package com.jujin.agent.profile;

import com.jujin.agent.analysis.DiagnosisResult;
import com.jujin.agent.analysis.DiagnosisStoreV2;
import com.jujin.agent.analysis.InvestStyleProfile;
import com.jujin.agent.data.Market;
import com.jujin.agent.profile.InvestorProfile.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 基于诊断结果的股票推荐器（重构版）
 *
 * <p>核心逻辑：
 * <ul>
 *   <li>从DiagnosisStore加载对应风格的诊断结果
 *   <li>基于decision + confidence + position评分
 *   <li>只推荐BUY/OVERWEIGHT决策的股票
 *   <li>根据用户风险承受能力过滤
 * </ul>
 */
public class StyleBasedStockPickerV2 {

    private static final Logger LOG = LoggerFactory.getLogger(StyleBasedStockPickerV2.class);

    private final DiagnosisStoreV2 diagnosisStore;
    private final StyleMatcher styleMatcher;

    public StyleBasedStockPickerV2(
        DiagnosisStoreV2 diagnosisStore,
        StyleMatcher styleMatcher
    ) {
        this.diagnosisStore = diagnosisStore;
        this.styleMatcher = styleMatcher;
    }

    /**
     * 推荐股票
     *
     * @param profile 用户画像
     * @param market 市场
     * @param topN 返回Top N推荐
     * @return 推荐股票列表
     */
    public List<StockRecommendation> recommend(
        InvestorProfile profile,
        Market market,
        int topN
    ) {
        if (profile == null) {
            LOG.warn("Null profile provided, returning empty recommendations");
            return Collections.emptyList();
        }

        // 1. 映射到投资风格
        InvestStyleProfile styleProfile = styleMatcher.matchStyle(profile);
        String investStyle = styleProfile.id();

        LOG.info("Recommending for user {} with style {} (investStyle: {})",
            profile.userId(), profile.style(), investStyle);

        // 2. 从DiagnosisStore加载该风格下的所有诊断结果
        List<Map<String, Object>> diagnosisResults =
            diagnosisStore.loadByStyle(market, investStyle, 500);

        if (diagnosisResults.isEmpty()) {
            LOG.warn("No diagnosis results found for style: {}", investStyle);
            return Collections.emptyList();
        }

        LOG.info("Loaded {} diagnosis results for style: {}",
            diagnosisResults.size(), investStyle);

        // 3. 筛选 + 评分 + 排序
        List<StockRecommendation> recommendations = diagnosisResults.stream()
            .filter(r -> isRecommendable(r, profile))     // 筛选
            .map(r -> evaluate(r, profile, market))       // 评分
            .sorted(Comparator.comparingDouble(           // 排序
                StockRecommendation::score).reversed())
            .limit(topN)
            .collect(Collectors.toList());

        LOG.info("Generated {} recommendations for user {}",
            recommendations.size(), profile.userId());

        return recommendations;
    }

    /**
     * 判断是否可推荐
     */
    private boolean isRecommendable(
        Map<String, Object> diagnosis,
        InvestorProfile profile
    ) {
        String decisionStr = (String) diagnosis.get("decision");
        DiagnosisResult.Decision decision =
            DiagnosisResult.Decision.valueOf(decisionStr);

        // 根据风险承受能力过滤
        switch (profile.riskTolerance()) {
            case CONSERVATIVE:
                // 保守型：只推荐BUY和OVERWEIGHT
                return decision == DiagnosisResult.Decision.BUY ||
                       decision == DiagnosisResult.Decision.OVERWEIGHT;

            case AGGRESSIVE:
                // 进取型：推荐BUY、OVERWEIGHT、HOLD
                return decision != DiagnosisResult.Decision.SELL &&
                       decision != DiagnosisResult.Decision.UNDERWEIGHT;

            case BALANCED:
                // 稳健型：推荐BUY、OVERWEIGHT
                return decision == DiagnosisResult.Decision.BUY ||
                       decision == DiagnosisResult.Decision.OVERWEIGHT;
        }

        return false;
    }

    /**
     * 评分（基于诊断结果 + 用户画像）
     */
    private StockRecommendation evaluate(
        Map<String, Object> diagnosis,
        InvestorProfile profile,
        Market market
    ) {
        String code = (String) diagnosis.get("code");
        String name = (String) diagnosis.get("name");
        Integer confidence = (Integer) diagnosis.get("confidence");
        Integer position = (Integer) diagnosis.get("position");
        String decisionStr = (String) diagnosis.get("decision");
        String reasoning = (String) diagnosis.get("reasoning");

        DiagnosisResult.Decision decision =
            DiagnosisResult.Decision.valueOf(decisionStr);

        // 基础分：来自诊断置信度
        double baseScore = confidence != null ? confidence.doubleValue() : 50.0;

        // 决策加权
        double decisionWeight = getDecisionWeight(decision, profile.riskTolerance());

        // 仓位加权
        double positionWeight = position != null ? position.doubleValue() : 0.0;

        // 综合评分
        double finalScore = baseScore * 0.6           // 置信度权重60%
                          + decisionWeight * 0.3     // 决策权重30%
                          + positionWeight * 0.1;    // 仓位权重10%

        // 限制在0-100之间
        finalScore = Math.max(0, Math.min(100, finalScore));

        // 生成推荐理由
        String reason = generateReason(diagnosis, profile);

        return new StockRecommendation(
            code,
            name != null ? name : code,
            market,
            finalScore,
            reason,
            profile.style()
        );
    }

    /**
     * 决策权重
     */
    private double getDecisionWeight(
        DiagnosisResult.Decision decision,
        RiskTolerance risk
    ) {
        return switch (decision) {
            case BUY -> risk == RiskTolerance.AGGRESSIVE ? 100.0 : 90.0;
            case OVERWEIGHT -> 80.0;
            case HOLD -> 60.0;
            case UNDERWEIGHT -> 40.0;
            case SELL -> 20.0;
        };
    }

    /**
     * 生成推荐理由
     */
    private String generateReason(
        Map<String, Object> diagnosis,
        InvestorProfile profile
    ) {
        List<String> reasons = new ArrayList<>();

        String decision = (String) diagnosis.get("decision");
        Integer confidence = (Integer) diagnosis.get("confidence");
        Integer position = (Integer) diagnosis.get("position");
        String reasoning = (String) diagnosis.get("reasoning");

        // 决策和置信度
        reasons.add(String.format("%s (置信度: %d%%)", decision, confidence));

        // 仓位建议
        if (position != null && position > 0) {
            reasons.add(String.format("建议仓位: %d%%", position));
        }

        // 诊断摘要
        if (reasoning != null && !reasoning.isBlank()) {
            String summary = reasoning.length() > 50
                ? reasoning.substring(0, 50) + "..."
                : reasoning;
            reasons.add(summary);
        }

        return String.join(" | ", reasons);
    }

    /**
     * 股票推荐
     */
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
            return Double.compare(other.score, this.score); // 降序
        }

        @Override
        public String toString() {
            return String.format("%s %s (%.1f分) - %s", code, name, score, reason);
        }
    }
}
