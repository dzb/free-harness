package com.jujin.agent.strategy;

import com.jujin.agent.strategy.def.GarpStrategyDef;
import com.jujin.agent.strategy.def.MomentumStrategyDef;
import com.jujin.agent.strategy.def.ValueStrategyDef;

import java.util.Arrays;
import java.util.Map;

/**
 * 策略定义枚举 — 三策略递进: 价值(保守)→GARP(平衡)→动量(激进)。
 *
 * <p>每个常量委托给独立的策略定义类({@code freeway-agent-strategy/def/}),
 * 便于扩展新策略而不修改核心枚举逻辑。
 *
 * <p>新增策略只需:
 * <ol>
 *   <li>新建 XxxStrategyDef.java (因子权重+元数据)
 *   <li>在下面加一个枚举常量
 *   <li>BatchScoreEngine / StrategyBacktestService 自动生效
 * </ol>
 */
public enum StrategyDef {

    /** 价值逆向 — 大市值龙头,稳定分红,低估值,等风来。保守型。 */
    VALUE(ValueStrategyDef.ID, ValueStrategyDef.LABEL, ValueStrategyDef.DESCRIPTION,
        ValueStrategyDef.WEIGHTS_4D, ValueStrategyDef.SUGGESTED_DAYS,
        ValueStrategyDef.BENCHMARK, "价值型: 大市值龙头,盈利稳定,分红可靠",
        ValueStrategyDef.factorWeights()),

    /** 趋势动量 — 强势趋势,热点板块,放量突破。激进型,偏小市值。 */
    MOMENTUM(MomentumStrategyDef.ID, MomentumStrategyDef.LABEL, MomentumStrategyDef.DESCRIPTION,
        MomentumStrategyDef.WEIGHTS_4D, MomentumStrategyDef.SUGGESTED_DAYS,
        MomentumStrategyDef.BENCHMARK, "动量型: 强势趋势,热门板块,放量突破",
        MomentumStrategyDef.factorWeights()),

    /** GARP — 以合理价格买成长。平衡型。 */
    GARP(GarpStrategyDef.ID, GarpStrategyDef.LABEL, GarpStrategyDef.DESCRIPTION,
        GarpStrategyDef.WEIGHTS_4D, GarpStrategyDef.SUGGESTED_DAYS,
        GarpStrategyDef.BENCHMARK, "成长型: 高成长+合理估值+行业景气",
        GarpStrategyDef.factorWeights());

    private final String id;
    private final String label;
    private final String description;
    private final double[] weights;
    private final int suggestedDays;
    private final String benchmarkCode;
    private final String reasonTemplate;
    private final Map<Factor, Double> factorWeights;

    StrategyDef(String id, String label, String description,
                double[] weights, int suggestedDays, String benchmarkCode,
                String reasonTemplate, Map<Factor, Double> factorWeights) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.weights = weights;
        this.suggestedDays = suggestedDays;
        this.benchmarkCode = benchmarkCode;
        this.reasonTemplate = reasonTemplate;
        this.factorWeights = factorWeights;
    }

    public String id() { return id; }
    public String label() { return label; }
    public String description() { return description; }
    public double[] weights() { return weights; }
    public int suggestedDays() { return suggestedDays; }
    public String benchmarkCode() { return benchmarkCode; }
    public String reasonTemplate() { return reasonTemplate; }
    public Map<Factor, Double> factorWeights() { return factorWeights; }

    /** @deprecated 被 {@link #score(StockFactors)} 取代 */
    @Deprecated
    public double[] effectiveWeights() {
        return StrategyWeights.effective(this);
    }

    /** @deprecated 被 {@link #score(StockFactors)} 取代 */
    @Deprecated
    public double composite(double tech, double fund, double sent, double flow) {
        double[] w = effectiveWeights();
        return Math.max(0, Math.min(100,
            tech * w[0] + fund * w[1] + sent * w[2] + flow * w[3]));
    }

    /** 多因子引擎综合分。 */
    public double score(StockFactors factors) {
        return factors.score(factorWeights);
    }

    /** 根据 id 查找,支持别名。 */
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

    /** @deprecated 被 {@link #score(StockFactors)} 取代 */
    @Deprecated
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
