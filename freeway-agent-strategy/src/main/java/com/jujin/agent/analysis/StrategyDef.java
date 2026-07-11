package com.jujin.agent.analysis;

import java.util.Arrays;
import java.util.Optional;

/**
 * 策略定义枚举 — 评分权重、持仓周期、标签的单一事实来源。
 *
 * <p>新增策略只需加一个枚举常量，BatchScoreEngine 和 StrategyBacktestService
 * 自动生效，无需改其他代码。
 */
public enum StrategyDef {

    VALUE("value", "价值型",
        "低估值+高ROE+稳定盈利",
        new double[]{0.10, 0.60, 0.10, 0.20},
        120, "000905",   // ~6个月 / 中证500 (000300 K线数据缺失)
        "价值型: 技术面偏强，基本面优秀"),

    MOMENTUM("momentum", "动量型",
        "趋势强度+量价关系",
        new double[]{0.28, 0.20, 0.32, 0.20},
        40, "000905",    // ~2个月 / 中证500
        "动量型: 技术面强势，基本面稳健"),

    GARP("garp", "GARP",
        "以合理价格买成长（成长与价值平衡）",
        new double[]{0.30, 0.40, 0.15, 0.15},
        80, "000906",    // ~4个月 / 中证800
        "成长型: 技术面强势，基本面优秀");

    private final String id;
    private final String label;
    private final String description;
    private final double[] weights;          // [tech, fund, sent, flow]
    private final int suggestedDays;         // 建议调仓间隔（交易日）
    private final String benchmarkCode;      // 对标基准指数代码
    private final String reasonTemplate;     // 荐股理由模板片段

    StrategyDef(String id, String label, String description,
                double[] weights, int suggestedDays, String benchmarkCode,
                String reasonTemplate) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.weights = weights;
        this.suggestedDays = suggestedDays;
        this.benchmarkCode = benchmarkCode;
        this.reasonTemplate = reasonTemplate;
    }

    public String id() { return id; }
    public String label() { return label; }
    public String description() { return description; }
    public double[] weights() { return weights; }
    public int suggestedDays() { return suggestedDays; }
    public String benchmarkCode() { return benchmarkCode; }
    public String reasonTemplate() { return reasonTemplate; }

    /** 获取有效权重 — 优先使用校准结果，没有则用内置默认。 */
    public double[] effectiveWeights() {
        return StrategyWeights.effective(this);
    }

    /** 综合分 = weighted(tech, fund, sent, flow)，使用有效权重。 */
    public double composite(double tech, double fund, double sent, double flow) {
        double[] w = effectiveWeights();
        return Math.max(0, Math.min(100,
            tech * w[0] + fund * w[1] + sent * w[2] + flow * w[3]));
    }

    /** 根据 id 查找，支持别名。 */
    public static StrategyDef fromId(String id) {
        if (id == null || id.isBlank()) return VALUE;
        var lower = id.toLowerCase().strip();
        return switch (lower) {
            case "trend", "momentum" -> MOMENTUM;
            case "growth", "garp"   -> GARP;
            case "valuecontrarian", "value" -> VALUE;
            default -> Arrays.stream(values())
                .filter(s -> s.id.equals(lower))
                .findFirst()
                .orElse(VALUE);
        };
    }

    /**
     * 策略参数覆盖 — 用于权重校准期间覆盖默认权重。
     * 保留原始 id/label/suggestedDays，只替换 weights。
     */
    public static final class Override {
        private final StrategyDef base;
        private final double[] weights;

        public Override(StrategyDef base, double[] weights) {
            this.base = base;
            this.weights = weights;
        }

        public String id() { return base.id(); }
        public String label() { return base.label(); }
        public double[] weights() { return weights; }
        public int suggestedDays() { return base.suggestedDays(); }
        public String benchmarkCode() { return base.benchmarkCode(); }
        public String reasonTemplate() { return base.reasonTemplate(); }

        public double composite(double tech, double fund, double sent, double flow) {
            return Math.max(0, Math.min(100,
                tech * weights[0] + fund * weights[1] + sent * weights[2] + flow * weights[3]));
        }
    }
}
