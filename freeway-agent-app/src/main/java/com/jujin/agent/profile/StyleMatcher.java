package com.jujin.agent.profile;

import com.jujin.agent.analyst.InvestStyleProfile;
import com.jujin.agent.profile.InvestorProfile.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 风格匹配器 - 将用户画像映射到诊断系统的投资风格
 *
 * <p>核心功能：
 * <ul>
 *   <li>InvestorProfile → InvestStyleProfile 映射
 *   <li>生成诊断参数（风险偏好、仓位限制等）
 *   <li>动态调整策略参数
 * </ul>
 */
public class StyleMatcher {

    private static final Logger LOG = LoggerFactory.getLogger(StyleMatcher.class);

    /**
     * 匹配投资风格
     *
     * @param profile 用户画像
     * @return 诊断系统使用的投资风格配置
     */
    public InvestStyleProfile matchStyle(InvestorProfile profile) {
        if (profile == null) {
            LOG.warn("Null profile provided, using default style");
            return InvestStyleProfile.of("value");
        }

        // 根据画像的投资风格映射到InvestStyleProfile
        String styleId = mapToStyleId(profile.style());

        LOG.info("Matched style for user {}: {} -> {}",
            profile.userId(), profile.style(), styleId);

        return InvestStyleProfile.of(styleId);
    }

    /**
     * 映射投资风格到styleId
     *
     * <p>映射关系：
     * <ul>
     *   <li>价值投资 → value（价值逆向）
     *   <li>成长投资 → garp（成长合理价）
     *   <li>均衡配置 → momentum（趋势动量，相对均衡）
     * </ul>
     */
    private String mapToStyleId(InvestmentStyle style) {
        return switch (style) {
            case VALUE -> "value";   // 价值投资 -> 价值逆向
            case GROWTH -> "garp";              // 成长投资 -> GARP (Growth at Reasonable Price)
            case BALANCED -> "momentum";        // 均衡配置 -> 趋势动量（相对均衡）
        };
    }

    /**
     * 获取风格描述
     */
    public StyleDescription describeStyle(InvestorProfile profile) {
        if (profile == null) {
            return StyleDescription.createDefault();
        }

        String styleId = mapToStyleId(profile.style());
        String styleName = profile.style().label();
        String description = generateStyleDescription(profile);
        String[] strengths = getStyleStrengths(profile.style());
        String[] risks = getStyleRisks(profile.style());
        String[] suitableStocks = getSuitableStockTypes(profile.style());

        return new StyleDescription(
            styleId,
            styleName,
            description,
            strengths,
            risks,
            suitableStocks
        );
    }

    /**
     * 生成风格描述
     */
    private String generateStyleDescription(InvestorProfile profile) {
        return switch (profile.style()) {
            case VALUE -> String.format(
                "价值投资策略，适合风险承受能力为%s、投资期限%s的投资者。" +
                "关注低估值、高分红股票，追求长期稳定回报。",
                profile.riskTolerance().label(),
                profile.horizon().label()
            );
            case GROWTH -> String.format(
                "成长投资策略，适合风险承受能力为%s、投资期限%s的投资者。" +
                "关注高成长性、强趋势股票，追求资本增值。",
                profile.riskTolerance().label(),
                profile.horizon().label()
            );
            case BALANCED -> String.format(
                "均衡配置策略，适合风险承受能力为%s、投资期限%s的投资者。" +
                "结合价值与成长，分散风险，追求稳健增长。",
                profile.riskTolerance().label(),
                profile.horizon().label()
            );
        };
    }

    /**
     * 获取风格优势
     */
    private String[] getStyleStrengths(InvestmentStyle style) {
        return switch (style) {
            case VALUE -> new String[]{
                "下跌风险相对较小",
                "长期收益稳定",
                "分红收益可观",
                "适合长期持有"
            };
            case GROWTH -> new String[]{
                "上涨潜力大",
                "适应市场趋势",
                "灵活调整仓位",
                "短期收益可观"
            };
            case BALANCED -> new String[]{
                "风险分散",
                "攻守兼备",
                "适应性强",
                "收益稳健"
            };
        };
    }

    /**
     * 获取风格风险
     */
    private String[] getStyleRisks(InvestmentStyle style) {
        return switch (style) {
            case VALUE -> new String[]{
                "可能错过高成长股票",
                "短期收益可能较低",
                "价值陷阱风险",
                "需要耐心等待"
            };
            case GROWTH -> new String[]{
                "波动性较大",
                "估值风险",
                "趋势反转风险",
                "需要及时止损"
            };
            case BALANCED -> new String[]{
                "收益可能不如单一策略",
                "需要更多研究",
                "调仓频率适中",
                "对市场判断要求高"
            };
        };
    }

    /**
     * 获取适合的股票类型
     */
    private String[] getSuitableStockTypes(InvestmentStyle style) {
        return switch (style) {
            case VALUE -> new String[]{
                "低PE、低PB蓝筹股",
                "高分红率股票",
                "行业龙头",
                "国企改革概念"
            };
            case GROWTH -> new String[]{
                "高成长性科技股",
                "行业景气度高的股票",
                "业绩持续增长股",
                "新兴产业龙头"
            };
            case BALANCED -> new String[]{
                "估值合理的成长股",
                "稳定分红的价值股",
                "行业配置分散",
                "大中小盘均衡"
            };
        };
    }

    /**
     * 风格描述
     */
    public record StyleDescription(
        String styleId,              // 风格ID
        String styleName,            // 风格名称
        String description,          // 详细描述
        String[] strengths,          // 优势
        String[] risks,              // 风险
        String[] suitableStocks      // 适合的股票类型
    ) {
        public static StyleDescription createDefault() {
            return new StyleDescription(
                "value",
                "价值投资",
                "关注低估值、高分红股票，追求长期稳定回报。",
                new String[]{"下跌风险小", "长期收益稳定"},
                new String[]{"可能错过高成长股票", "短期收益较低"},
                new String[]{"低PE蓝筹股", "高分红率股票"}
            );
        }
    }
}
