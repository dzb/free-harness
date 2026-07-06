package com.jujin.agent.profile;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.WatchlistStore;
import com.jujin.agent.profile.InvestorProfile.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 基于风格的股票推荐器
 *
 * <p>根据用户画像和投资风格，从自选股池中筛选并推荐股票。
 *
 * <p>推荐逻辑：
 * <ul>
 *   <li>价值投资：低PE、低PB、高分红率
 *   <li>成长投资：高成长性、强趋势、业绩增长
 *   <li>均衡配置：估值合理、基本面稳健、行业分散
 * </ul>
 */
public class StyleBasedStockPicker {

    private static final Logger LOG = LoggerFactory.getLogger(StyleBasedStockPicker.class);

    private final WatchlistStore watchlistStore;

    public StyleBasedStockPicker(WatchlistStore watchlistStore) {
        this.watchlistStore = watchlistStore;
    }

    /**
     * 推荐股票
     *
     * @param profile 用户画像
     * @param market 市场
     * @param topN 返回Top N推荐
     * @return 推荐股票列表
     */
    public List<StockRecommendation> recommend(InvestorProfile profile, Market market, int topN) {
        if (profile == null) {
            LOG.warn("Null profile provided, returning empty recommendations");
            return Collections.emptyList();
        }

        // 获取自选股池
        Set<String> watchlist = watchlistStore.load(market);
        if (watchlist.isEmpty()) {
            LOG.warn("Empty watchlist for market {}, returning empty recommendations", market);
            return Collections.emptyList();
        }

        LOG.info("Recommending stocks for user {} with style {}, market {}, pool size: {}",
            profile.userId(), profile.style(), market, watchlist.size());

        // 根据风格筛选股票
        List<StockRecommendation> candidates = watchlist.stream()
            .map(code -> evaluateStock(code, profile, market))
            .filter(rec -> rec.score() > 0)  // 过滤掉不合适的股票
            .sorted(Comparator.comparingDouble(StockRecommendation::score).reversed())
            .limit(topN)
            .collect(Collectors.toList());

        LOG.info("Generated {} recommendations for user {}", candidates.size(), profile.userId());

        return candidates;
    }

    /**
     * 评估单只股票
     */
    private StockRecommendation evaluateStock(String code, InvestorProfile profile, Market market) {
        double score = calculateScore(code, profile);
        String reason = generateReason(code, profile);

        return new StockRecommendation(
            code,
            getStockName(code),
            market,
            score,
            reason,
            profile.style()
        );
    }

    /**
     * 计算综合评分（0-100）
     */
    private double calculateScore(String code, InvestorProfile profile) {
        double baseScore = 50.0;  // 基础分

        // 根据投资风格调整评分
        double styleScore = calculateStyleScore(code, profile.style());

        // 根据风险承受能力调整
        double riskScore = calculateRiskScore(code, profile.riskTolerance());

        // 根据投资期限调整
        double horizonScore = calculateHorizonScore(code, profile.horizon());

        // 综合评分（加权平均）
        double finalScore = styleScore * 0.5 + riskScore * 0.3 + horizonScore * 0.2;

        // 限制在0-100
        return Math.max(0, Math.min(100, finalScore));
    }

    /**
     * 计算风格匹配分数
     */
    private double calculateStyleScore(String code, InvestmentStyle style) {
        // 简化版：基于股票代码模式
        // 实际应该结合实时市场数据（PE、PB、成长性等）

        return switch (style) {
            case VALUE -> {
                // 价值投资偏好：大盘蓝筹、银行、保险、消费
                if (isLargeCapStock(code)) yield 80.0;
                if (isFinancialStock(code)) yield 75.0;
                if (isConsumerStock(code)) yield 70.0;
                yield 50.0;
            }
            case GROWTH -> {
                // 成长投资偏好：科技、医药、新能源
                if (isTechStock(code)) yield 85.0;
                if (isMedicalStock(code)) yield 80.0;
                if (isNewEnergyStock(code)) yield 75.0;
                yield 50.0;
            }
            case BALANCED -> {
                // 均衡配置：行业龙头、稳健成长
                if (isIndustryLeader(code)) yield 75.0;
                yield 60.0;
            }
        };
    }

    /**
     * 计算风险匹配分数
     */
    private double calculateRiskScore(String code, RiskTolerance risk) {
        return switch (risk) {
            case CONSERVATIVE -> {
                // 保守型：偏好大盘、低波动
                if (isLargeCapStock(code)) yield 80.0;
                if (isVolatileStock(code)) yield 40.0;  // 高波动性股票扣分
                yield 60.0;
            }
            case AGGRESSIVE -> {
                // 进取型：接受高波动、小盘股
                if (isSmallCapStock(code)) yield 75.0;
                if (isVolatileStock(code)) yield 70.0;
                yield 60.0;
            }
            case BALANCED -> 60.0;  // 稳健型：中性
        };
    }

    /**
     * 计算期限匹配分数
     */
    private double calculateHorizonScore(String code, InvestmentHorizon horizon) {
        return switch (horizon) {
            case LONG_TERM -> {
                // 长期：偏好基本面好、分红稳定
                if (isHighDividendStock(code)) yield 80.0;
                if (isLargeCapStock(code)) yield 75.0;
                yield 60.0;
            }
            case SHORT_TERM -> {
                // 短期：偏好热点、高beta
                if (isHotSectorStock(code)) yield 75.0;
                if (isVolatileStock(code)) yield 70.0;
                yield 60.0;
            }
            case MEDIUM_TERM -> 60.0;  // 中期：中性
        };
    }

    /**
     * 生成推荐理由
     */
    private String generateReason(String code, InvestorProfile profile) {
        List<String> reasons = new ArrayList<>();

        // 根据风格生成理由
        switch (profile.style()) {
            case VALUE -> {
                if (isLargeCapStock(code)) reasons.add("大盘蓝筹，估值合理");
                if (isHighDividendStock(code)) reasons.add("高分红率");
                if (isFinancialStock(code)) reasons.add("金融行业龙头");
            }
            case GROWTH -> {
                if (isTechStock(code)) reasons.add("科技成长股");
                if (isNewEnergyStock(code)) reasons.add("新能源赛道");
                if (isMedicalStock(code)) reasons.add("医药创新");
            }
            case BALANCED -> {
                if (isIndustryLeader(code)) reasons.add("行业龙头");
                reasons.add("基本面稳健");
            }
        }

        // 根据风险承受能力补充
        if (profile.riskTolerance() == RiskTolerance.CONSERVATIVE && isLargeCapStock(code)) {
            reasons.add("适合保守型投资");
        }

        return reasons.isEmpty() ? "综合评分良好" : String.join("；", reasons);
    }

    // ========== 股票特征判断方法（简化版） ==========

    private boolean isLargeCapStock(String code) {
        // 简化判断：600、000开头的部分是大盘股
        return code.startsWith("600") || code.startsWith("000");
    }

    private boolean isSmallCapStock(String code) {
        // 简化判断：300、688开头
        return code.startsWith("300") || code.startsWith("688");
    }

    private boolean isFinancialStock(String code) {
        // 银行（60xxxx）、保险（60xxxx）
        return code.matches("60(0|1|2)\\d{3}");
    }

    private boolean isConsumerStock(String code) {
        // 消费类：600519（茅台）等
        return code.equals("600519") || code.startsWith("60087");
    }

    private boolean isTechStock(String code) {
        // 科技股：688、300开头
        return code.startsWith("688") || code.startsWith("300");
    }

    private boolean isMedicalStock(String code) {
        // 医药：300、600开头的部分
        return code.startsWith("3006") || code.startsWith("6006");
    }

    private boolean isNewEnergyStock(String code) {
        // 新能源：300750（宁德时代）等
        return code.equals("300750") || code.startsWith("6888");
    }

    private boolean isVolatileStock(String code) {
        // 高波动：创业板、科创板
        return code.startsWith("300") || code.startsWith("688");
    }

    private boolean isHighDividendStock(String code) {
        // 高分红：银行、保险、消费龙头
        return isFinancialStock(code) || code.equals("600519");
    }

    private boolean isHotSectorStock(String code) {
        // 热点板块：科技、新能源
        return isTechStock(code) || isNewEnergyStock(code);
    }

    private boolean isIndustryLeader(String code) {
        // 行业龙头（简化判断）
        return isLargeCapStock(code) || code.equals("600519") || code.equals("300750");
    }

    private Market determineMarket(String code) {
        if (code.startsWith("6") || code.startsWith("0") || code.startsWith("3")) {
            return Market.CN;
        } else if (code.length() <= 5 && code.matches("\\d+")) {
            return Market.HK;
        } else {
            return Market.US;
        }
    }

    private String getStockName(String code) {
        // 简化版：返回代码
        // 实际应该从数据库或缓存获取
        return switch (code) {
            case "600519" -> "贵州茅台";
            case "300750" -> "宁德时代";
            case "000858" -> "五粮液";
            default -> code;
        };
    }

    /**
     * 股票推荐结果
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
            return Double.compare(other.score, this.score);  // 降序
        }
    }
}
