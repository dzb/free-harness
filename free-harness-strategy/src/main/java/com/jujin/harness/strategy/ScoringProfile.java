package com.jujin.harness.strategy;

import java.util.EnumMap;
import java.util.Map;

/**
 * 策略定义 — 规范 id 与带符号因子权重的单一事实来源。
 *
 * <p>因子权重由多因子引擎 {@link FactorEngine} 读取, 经 {@link #score(StockFactors)}
 * 归一化为 0-100 综合分, 是评分的唯一入口。
 *
 * <p>新增策略只需加一个枚举常量, {@link BatchScoreEngine} 与内置策略插件自动生效。
 */
public enum ScoringProfile {

    VALUE("value", valueFactors()),

    MOMENTUM("momentum", momentumFactors()),

    GARP("garp", garpFactors()),

    AIGU("aigu", aiguFactors());

    private final String id;
    private final Map<Factor, Double> factorWeights;

    ScoringProfile(String id, Map<Factor, Double> factorWeights) {
        this.id = id;
        this.factorWeights = factorWeights;
    }

    public String id() { return id; }

    /**
     * 多因子引擎综合分 — 以本策略的带符号因子权重读取 {@link StockFactors}，
     * 客观因子强度经哲学符号加权后归一化为 0-100。
     */
    public double score(StockFactors factors) {
        return factors.score(weights());
    }

    /** 策略权重（只读）；AIGU 的 aigu.weight.* 每次按当前 CalibrationSettings 计算。 */
    public Map<Factor, Double> weights() {
        if (this == AIGU) return java.util.Collections.unmodifiableMap(aiguFactors());
        return java.util.Collections.unmodifiableMap(factorWeights);
    }

    /** 根据 id 查找（严格版）：未知 id 返回 empty，调用方决定 fail-fast。 */
    public static java.util.Optional<ScoringProfile> find(String id) {
        if (id == null || id.isBlank()) return java.util.Optional.empty();
        var lower = id.toLowerCase().strip();
        return java.util.Optional.ofNullable(switch (lower) {
            case "trend", "momentum" -> MOMENTUM;
            case "growth", "garp"   -> GARP;
            case "valuecontrarian", "value" -> VALUE;
            case "艾古", "aigutech", "aigu2", "quant", "quantitative" -> AIGU;
            default -> java.util.Arrays.stream(values())
                .filter(s -> s.id.equals(lower))
                .findFirst()
                .orElse(null);
        });
    }

    /** Strict scoring-path lookup: unknown ids fail instead of silently behaving as VALUE. */
    public static ScoringProfile require(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException(
            "未知策略评分 profile: " + id));
    }

    /** 根据 id 查找，支持别名；未知 id 回落 VALUE（历史语义，策略 id 解析请用严格版）。 */
    public static ScoringProfile fromId(String id) {
        return find(id).orElse(VALUE);
    }

    /**
     * 评分权重指纹 — 评分缓存文件名必须带上它，否则运行期改标定/权重后会命中旧排名。
     * 只含本 profile 的权重（标定值在枚举初始化时已固化进权重）。
     */
    public String cacheFingerprint() {
        return cacheFingerprint(id, weights());
    }

    static String cacheFingerprint(String id, java.util.Map<Factor, Double> weights) {
        var sb = new StringBuilder(id).append('|');
        weights.entrySet().stream()
            .sorted(java.util.Map.Entry.comparingByKey())
            .forEach(e -> sb.append(e.getKey().name()).append('=').append(e.getValue()).append(';'));
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", digest[i]));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子权重定义（带符号: 正=因子强度越高越加分, 负=越高越减分）
    // ═══════════════════════════════════════════════════════════════

    /** VALUE: 低估值+高ROE+稳定盈利。质量+估值正权重, 估值偏高减分。 */
    private static Map<Factor, Double> valueFactors() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        w.put(Factor.EPS_GROWTH, 0.10);
        w.put(Factor.REV_GROWTH, 0.05);
        w.put(Factor.ROE, 0.15);
        w.put(Factor.GROSS_MARGIN, 0.05);
        w.put(Factor.NET_MARGIN, 0.05);
        w.put(Factor.STABILITY, 0.05);
        w.put(Factor.CURRENT_RATIO, 0.03);
        w.put(Factor.PE, -0.10);
        w.put(Factor.PB, -0.06);
        w.put(Factor.PS, -0.04);
        w.put(Factor.DIVIDEND, 0.05);
        w.put(Factor.MOMENTUM, 0.05);
        w.put(Factor.PRICE52W, 0.02);
        w.put(Factor.VOLUME, 0.01);
        w.put(Factor.VOL_PRICE_DIV, 0.02);
        w.put(Factor.SENTIMENT, 0.02);
        w.put(Factor.FLOW, 0.02);
        w.put(Factor.SECTOR_HEAT, 0.02);
        w.put(Factor.DEBT, -0.03);
        // 艾古理论: 价值型以吸筹/路线图为主, 反转轻度加分
        w.put(Factor.REVERSAL, 0.03);
        w.put(Factor.ACCUMULATION, 0.05);
        w.put(Factor.ROADMAP, 0.05);
        w.put(Factor.COUNTER_STRIKE, 0.02);
        w.put(Factor.SUPPLY_EXHAUST, 0.01);
        w.put(Factor.REVENUE_SCALE, 0.05);
        w.put(Factor.ASSET_SCALE, 0.03);
        w.put(Factor.TRUE_PROFIT, 0.05);
        w.put(Factor.CASH_QUALITY, 0.02);
        w.put(Factor.EQUITY_MULTIPLIER, -0.03);
        w.put(Factor.SECTOR_EARNINGS, 0.05);
        return w;
    }

    /** MOMENTUM: 趋势+量价。动量/量价/资金流正权重, 反转与基本面偏中性。 */
    private static Map<Factor, Double> momentumFactors() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        w.put(Factor.EPS_GROWTH, 0.03);
        w.put(Factor.REV_GROWTH, 0.02);
        w.put(Factor.ROE, 0.03);
        w.put(Factor.GROSS_MARGIN, 0.01);
        w.put(Factor.NET_MARGIN, 0.01);
        w.put(Factor.STABILITY, 0.02);
        w.put(Factor.CURRENT_RATIO, 0.01);
        w.put(Factor.PE, -0.02);
        w.put(Factor.PB, -0.01);
        w.put(Factor.PS, -0.01);
        w.put(Factor.DIVIDEND, 0.01);
        w.put(Factor.MOMENTUM, 0.12);
        w.put(Factor.PRICE52W, 0.08);
        w.put(Factor.VOLUME, 0.08);
        w.put(Factor.VOL_PRICE_DIV, 0.08);
        // 板块领导力(个股相对板块超额): 趋势的横向确认, 非重复计数
        w.put(Factor.MOMENTUM_LEADERSHIP, 0.04);
        w.put(Factor.SENTIMENT, 0.05);
        w.put(Factor.FLOW, 0.05);
        w.put(Factor.SECTOR_HEAT, 0.05);
        w.put(Factor.DEBT, -0.01);
        // 艾古理论: 动量型偏趋势跟随, 反转/吸筹/路线图中性
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.0);
        w.put(Factor.ROADMAP, 0.0);
        w.put(Factor.COUNTER_STRIKE, 0.0);
        w.put(Factor.SUPPLY_EXHAUST, 0.0);
        w.put(Factor.REVENUE_SCALE, -0.02);
        w.put(Factor.ASSET_SCALE, -0.02);
        w.put(Factor.TRUE_PROFIT, 0.02);
        w.put(Factor.CASH_QUALITY, 0.01);
        w.put(Factor.EQUITY_MULTIPLIER, -0.02);
        w.put(Factor.SECTOR_EARNINGS, 0.02);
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
        return w;
    }

    /** AIGU: 形态事件驱动。候选排序仅作预筛(逆击/吸筹/路线图/量价健康优先),
     * 实际入场由 AiguFramework 的 R 规则触发, 不依赖综合分高低。 */
    private static Map<Factor, Double> aiguFactors() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        w.put(Factor.MOMENTUM, 0.05);
        w.put(Factor.VOLUME, 0.10);
        w.put(Factor.VOL_PRICE_DIV, 0.12);      // 量价背离是核心基元
        w.put(Factor.REVERSAL, 0.12);           // 逆击形态
        w.put(Factor.ACCUMULATION, 0.12);       // 吸筹
        w.put(Factor.ROADMAP, 0.08);
        w.put(Factor.COUNTER_STRIKE, 0.15);     // 有效逆击一票通过
        w.put(Factor.SUPPLY_EXHAUST, 0.08);     // 空头健康释放
        // 艾古框架基元（与 AiguPrimitives 同源）。
        // 方向来自样本 IC（2025-03/06/09、2026-03 四个截面的 20 日前瞻收益）：
        // P 的 IC 均值为正（强者更强），上方近处套牢 IC 均值为负（阻力）。
        // v11 曾用 P=-0.08/O=-0.06：21 个月 +59.82%→+10.03%，主要是把右尾强票挤出前 50；
        // 改为小权重、P 正向，仅做轻微倾斜，避免破坏已标定的触发链。
        w.put(Factor.CHIP_PROFIT,
            com.jujin.harness.market.CalibrationSettings.num("aigu.weight.chipProfit", 0.04));
        w.put(Factor.OVERHEAD_PRESSURE,
            com.jujin.harness.market.CalibrationSettings.num("aigu.weight.overheadPressure", -0.02));
        w.put(Factor.PRICE52W, 0.03);
        w.put(Factor.SENTIMENT, 0.02);
        w.put(Factor.FLOW, 0.03);
        w.put(Factor.SECTOR_HEAT, 0.02);
        // 基本面弱相关(公理四: 机构=散户, 同一法则)但排除垃圾股
        w.put(Factor.ROE, 0.03);
        w.put(Factor.TRUE_PROFIT, 0.05);
        w.put(Factor.STABILITY, 0.02);
        w.put(Factor.DEBT, -0.02);
        w.put(Factor.REVENUE_SCALE, 0.02);
        return w;
    }
}