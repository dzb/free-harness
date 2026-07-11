package com.jujin.agent.profile;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 投资者画像 - 记录用户投资偏好和风险承受能力
 *
 * <p>通过ProfileGuidanceAgent引导用户完成画像构建，用于个性化推荐和风险控制。
 */
public record InvestorProfile(
    String userId,
    RiskTolerance riskTolerance,
    InvestmentHorizon horizon,
    InvestmentStyle style,
    BigDecimal totalCapital,       // 总资金（万元）
    BigDecimal maxSinglePosition,  // 单笔最大投资（万元）
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {

    /**
     * 风险承受能力
     */
    public enum RiskTolerance {
        CONSERVATIVE("保守型", "追求稳定，不愿承受本金损失"),
        BALANCED("稳健型", "接受适度风险，追求稳健增长"),
        AGGRESSIVE("进取型", "追求高收益，能承受较大波动");

        private final String label;
        private final String description;

        RiskTolerance(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String label() { return label; }
        public String description() { return description; }
    }

    /**
     * 投资期限
     */
    public enum InvestmentHorizon {
        SHORT_TERM("短期", "<1年", "快速获利"),
        MEDIUM_TERM("中期", "1-3年", "稳健增长"),
        LONG_TERM("长期", ">3年", "价值投资");

        private final String label;
        private final String duration;
        private final String goal;

        InvestmentHorizon(String label, String duration, String goal) {
            this.label = label;
            this.duration = duration;
            this.goal = goal;
        }

        public String label() { return label; }
        public String duration() { return duration; }
        public String goal() { return goal; }
    }

    /**
     * 投资风格
     */
    public enum InvestmentStyle {
        VALUE("价值投资", "低估值、高分红、长期持有"),
        GROWTH("成长投资", "高成长、强趋势、灵活操作"),
        BALANCED("均衡配置", "价值+成长，分散风险");

        private final String label;
        private final String description;

        InvestmentStyle(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String label() { return label; }
        public String description() { return description; }
    }

    /**
     * 创建默认画像（保守型、长期、价值投资、100万）
     */
    public static InvestorProfile createDefault(String userId) {
        LocalDateTime now = LocalDateTime.now();
        return new InvestorProfile(
            userId,
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE,
            BigDecimal.valueOf(100),  // 100万
            BigDecimal.valueOf(20),   // 单笔20万（20%）
            now,
            now
        );
    }

    /**
     * 验证画像有效性
     */
    public boolean isValid() {
        if (userId == null || userId.isBlank()) return false;
        if (riskTolerance == null || horizon == null || style == null) return false;
        if (totalCapital == null || totalCapital.compareTo(BigDecimal.ZERO) <= 0) return false;
        if (maxSinglePosition == null || maxSinglePosition.compareTo(BigDecimal.ZERO) <= 0) return false;
        if (maxSinglePosition.compareTo(totalCapital) > 0) return false;
        return true;
    }

    /**
     * 计算风险预算（80%仓位）
     */
    public BigDecimal riskBudget() {
        return totalCapital.multiply(BigDecimal.valueOf(0.8));
    }

    /**
     * 获取推荐的最大仓位比例
     */
    public double maxPositionRatio() {
        return switch (riskTolerance) {
            case CONSERVATIVE -> 0.15;  // 保守型最多15%
            case BALANCED -> 0.20;      // 稳健型最多20%
            case AGGRESSIVE -> 0.30;    // 进取型最多30%
        };
    }
}
