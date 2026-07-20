package com.jujin.agent.strategy;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * 策略定义枚举 — 评分权重、持仓周期、标签的单一事实来源。
 *
 * <p>每个常量定义两套权重:
 * <ol>
 *   <li><b>4 维权重</b> [tech, fund, sent, flow] — 旧评分路径 + 回测校准
 *   <li><b>因子权重</b> Map&lt;Factor, Double&gt; — 多因子引擎 {@link FactorEngine} 的客观因子,
 *       带符号读取, {@link #score(StockFactors)} 统一入口
 * </ol>
 *
 * <p>新增策略只需加一个枚举常量，BatchScoreEngine 和 StrategyBacktestService
 * 自动生效，无需改其他代码。
 */
public enum StrategyDef {

    VALUE("value", "价值型",
        "低估值+高ROE+稳定盈利",
        new double[]{0.10, 0.60, 0.10, 0.20},
        120, "000906.SH",   // ~6个月 / 中证800(覆盖沪深300+中证500,适合大市值)
        "价值型: 技术面偏强，基本面优秀",
        valueFactors()),

    MOMENTUM("momentum", "动量型",
        "趋势强度+量价关系",
        new double[]{0.28, 0.20, 0.32, 0.20},
        40, "000905.SH",    // ~2个月 / 中证500
        "动量型: 技术面强势，基本面稳健",
        momentumFactors()),

    GARP("garp", "GARP",
        "以合理价格买成长（成长与价值平衡）",
        new double[]{0.30, 0.40, 0.15, 0.15},
        80, "000906.SH",    // ~4个月 / 中证800
        "成长型: 技术面强势，基本面优秀",
        garpFactors());

    private final String id;
    private final String label;
    private final String description;
    private final double[] weights;          // [tech, fund, sent, flow]
    private final int suggestedDays;         // 建议调仓间隔（交易日）
    private final String benchmarkCode;      // 对标基准指数代码
    private final String reasonTemplate;     // 荐股理由模板片段
    private final Map<Factor, Double> factorWeights; // 因子级权重（多因子引擎）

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

    /**
     * 获取有效权重 — 优先使用校准结果，没有则用内置默认。
     * @deprecated 4 维旧路径,被 {@link #score(StockFactors)} 取代。仅 {@link StrategyWeights} 内部使用。
     */
    @Deprecated
    public double[] effectiveWeights() {
        return StrategyWeights.effective(this);
    }

    /**
     * 综合分 = weighted(tech, fund, sent, flow)，使用有效权重。
     * @deprecated 被 {@link #score(StockFactors)} 取代。因子权重编码投资哲学,不再校准。
     */
    @Deprecated
    public double composite(double tech, double fund, double sent, double flow) {
        double[] w = effectiveWeights();
        return Math.max(0, Math.min(100,
            tech * w[0] + fund * w[1] + sent * w[2] + flow * w[3]));
    }

    /**
     * 多因子引擎综合分 — 以本策略的带符号因子权重读取 {@link StockFactors}，
     * 客观因子强度经哲学符号加权后归一化为 0-100。
     *
     * <p>这是评分的新入口,与 {@link #composite(double, double, double, double)}
     * 并存;后者供回测校准等旧路径使用。
     */
    public double score(StockFactors factors) {
        return factors.score(factorWeights);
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

    // ═══════════════════════════════════════════════════════════════
    // 因子权重定义（带符号: 正=因子强度越高越加分, 负=越高越减分）
    // ═══════════════════════════════════════════════════════════════

    /** 价值型: 逆向+便宜+质量。估值负权重(贵=不好), 动量负权重(逆向), 质量+股息正权重。 */
    private static Map<Factor, Double> valueFactors() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        w.put(Factor.PE, -0.20);
        w.put(Factor.PB, -0.10);
        w.put(Factor.PS, -0.05);
        w.put(Factor.DIVIDEND, 0.08);
        w.put(Factor.ROE, 0.08);          // TRUE_PROFIT 分担盈利能力判断
        w.put(Factor.GROSS_MARGIN, 0.05);
        w.put(Factor.NET_MARGIN, 0.05);
        w.put(Factor.STABILITY, 0.05);
        w.put(Factor.CURRENT_RATIO, 0.03);
        w.put(Factor.DEBT, -0.03);
        w.put(Factor.MOMENTUM, -0.08);
        w.put(Factor.PRICE52W, -0.08);
        w.put(Factor.VOLUME, 0.0);
        w.put(Factor.VOL_PRICE_DIV, 0.05);
        w.put(Factor.SENTIMENT, -0.03);
        w.put(Factor.SECTOR_HEAT, -0.03);
        w.put(Factor.EPS_GROWTH, 0.0);
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.FLOW, 0.0);
        // 艾古理论
        w.put(Factor.REVERSAL, 0.05);
        w.put(Factor.ACCUMULATION, 0.10);
        w.put(Factor.ROADMAP, -0.05);
        // 规模: 大市值优先(流动性安全,价值股天然偏大)
        w.put(Factor.REVENUE_SCALE, 0.10);
        w.put(Factor.ASSET_SCALE, 0.08);
        // 好公司六维: TRUE_PROFIT(交互印证) + CASH_QUALITY + 杠杆惩罚
        w.put(Factor.TRUE_PROFIT, 0.15);       // min(CASH_QUALITY, ROE)
        w.put(Factor.CASH_QUALITY, 0.05);
        w.put(Factor.EQUITY_MULTIPLIER, -0.10); // 高杠杆=线性惩罚
        w.put(Factor.SECTOR_EARNINGS, 0.03);
        w.put(Factor.ROA, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);
        return w;
    }

    /** 动量型: 趋势为主。价格动量+量能+情绪+资金流全正权重, 估值/股息权重为0。 */
    private static Map<Factor, Double> momentumFactors() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        w.put(Factor.MOMENTUM, 0.20);
        w.put(Factor.PRICE52W, 0.14);
        w.put(Factor.VOLUME, 0.05);
        w.put(Factor.VOL_PRICE_DIV, -0.05);
        w.put(Factor.SENTIMENT, 0.10);
        w.put(Factor.FLOW, 0.08);
        w.put(Factor.SECTOR_HEAT, 0.08);
        w.put(Factor.EPS_GROWTH, 0.05);
        w.put(Factor.REV_GROWTH, 0.03);
        w.put(Factor.ROE, 0.04);
        w.put(Factor.GROSS_MARGIN, 0.02);
        // 动量增强
        w.put(Factor.MOMENTUM_CONFIRMED, 0.08);  // 量价确认
        w.put(Factor.MOMENTUM_ACCEL, 0.0);
        w.put(Factor.MOMENTUM_LEADERSHIP, 0.0);
        w.put(Factor.SECTOR_EARNINGS, 0.10);     // 站在光里: 行业景气
        // 艾古逆击信号: 逆击确认趋势延续, 供应消耗验证上涨基础
        w.put(Factor.COUNTER_STRIKE, 0.06);
        w.put(Factor.SUPPLY_EXHAUST, 0.04);
        w.put(Factor.PE, 0.0);
        w.put(Factor.PB, 0.0);
        w.put(Factor.PS, 0.0);
        w.put(Factor.DIVIDEND, 0.0);
        w.put(Factor.NET_MARGIN, 0.0);
        w.put(Factor.STABILITY, 0.0);
        w.put(Factor.CURRENT_RATIO, 0.0);
        w.put(Factor.DEBT, 0.0);
        // 艾古理论: 动量跟趋势, 反转→减分, 主升→加分, 吸筹中性
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.0);
        w.put(Factor.ROADMAP, 0.0);
        return w;
    }

    /** GARP: 以合理价格买成长。成长+质量正权重, 估值略负, 动量+资金流轻度正。 */
    private static Map<Factor, Double> garpFactors() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        w.put(Factor.EPS_GROWTH, 0.20);
        w.put(Factor.REV_GROWTH, 0.10);
        w.put(Factor.ROE, 0.15);
        w.put(Factor.GROSS_MARGIN, 0.05);
        w.put(Factor.NET_MARGIN, 0.05);
        w.put(Factor.STABILITY, 0.03);
        w.put(Factor.CURRENT_RATIO, 0.02);
        w.put(Factor.PE, -0.08);
        w.put(Factor.PB, -0.04);
        w.put(Factor.PS, -0.03);
        w.put(Factor.DIVIDEND, 0.03);
        w.put(Factor.MOMENTUM, 0.08);
        w.put(Factor.PRICE52W, 0.05);
        w.put(Factor.VOLUME, 0.03);
        w.put(Factor.VOL_PRICE_DIV, 0.0); // GARP 不关心量价背离
        w.put(Factor.SENTIMENT, 0.03);
        w.put(Factor.FLOW, 0.03);
        w.put(Factor.SECTOR_HEAT, 0.03);
        w.put(Factor.DEBT, -0.02);
        // 艾古理论: GARP 平衡型, 吸筹+路线图中位确认加分, 反转中性
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.08);
        w.put(Factor.ROADMAP, 0.10);
        // GARP 轻度参考逆击信号
        w.put(Factor.COUNTER_STRIKE, 0.03);
        w.put(Factor.SUPPLY_EXHAUST, 0.02);
        w.put(Factor.REVENUE_SCALE, -0.05);  // 中小市值偏好(成长股多在中小盘)
        w.put(Factor.ASSET_SCALE, -0.03);
        w.put(Factor.TRUE_PROFIT, 0.08);
        w.put(Factor.CASH_QUALITY, 0.03);
        w.put(Factor.EQUITY_MULTIPLIER, -0.05);
        w.put(Factor.SECTOR_EARNINGS, 0.08);
        w.put(Factor.ROA, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);
        return w;
    }

    /**
     * 策略参数覆盖 — 用于权重校准期间覆盖默认权重。
     * 保留原始 id/label/suggestedDays，只替换 weights。
     * @deprecated 4 维校准路径, 被 {@link #score(StockFactors)} 取代。
     */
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
