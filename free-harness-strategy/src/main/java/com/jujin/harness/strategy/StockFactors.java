package com.jujin.harness.strategy;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;

import java.util.EnumMap;
import java.util.Map;

/**
 * 一只股票在某时点的客观因子强度集合(0-100, 中性 50)。
 *
 * <p>由 {@link FactorEngine} 一次性算出自本地缓存,三种哲学共享同一份,
 * 各自用带符号权重读取。无数据的因子留缺省(中性 50),读取时跳过或按中性计。
 */
public final class StockFactors {

    private final Map<Factor, Double> intensities;

    public StockFactors(Map<Factor, Double> intensities) {
        this.intensities = intensities;
    }

    /** 因子强度;无数据返回中性 50。 */
    public double get(Factor f) {
        Double v = intensities.get(f);
        return v != null ? v : Factor.NEUTRAL;
    }

    public boolean has(Factor f) {
        return intensities.containsKey(f);
    }

    /** 注入策略专有因子（回测时由 ScoringSignalProvider 补充逆击等信号）。 */
    public void put(Factor f, double value) {
        intensities.put(f, value);
    }

    /**
     * 按策略权重读取并算分(0-100, 裁剪)。
     * 权重可正可负:正=该因子强度越高越加分,负=越高越减分。
     *
     * <p>缺失因子按中性 50 计入分母（贡献 0），不再把缺失权重从分母删掉。
     * 旧实现只拿有值因子重新归一，会让仅一项有值的股票直接打到 100（F6）。
     * 覆盖度通过 {@link #scoreDetail} 暴露，调用方可据此过滤或标注。
     *
     * <p>以 50 为中心做增量: {@code 50 + Σ wᵢ·(fᵢ−50) / Σ|wᵢ|}。
     */
    public double score(Map<Factor, Double> weights) {
        return scoreDetail(weights).score();
    }

    /** 评分明细：分数、实际可用权重占比、缺项列表、逐因子贡献。 */
    public ScoreDetail scoreDetail(Map<Factor, Double> weights) {
        double sum = 0, totalWeight = 0, availableWeight = 0;
        var missing = new java.util.ArrayList<Factor>();
        var rawContributions = new java.util.EnumMap<Factor, Double>(Factor.class);
        for (var e : weights.entrySet()) {
            double w = e.getValue();
            if (w == 0) continue;
            totalWeight += Math.abs(w);
            if (!has(e.getKey())) {
                missing.add(e.getKey());
                continue;
            }
            availableWeight += Math.abs(w);
            double contribution = w * (get(e.getKey()) - Factor.NEUTRAL);
            sum += contribution;
            rawContributions.put(e.getKey(), contribution);
        }
        var contributions = new java.util.EnumMap<Factor, Double>(Factor.class);
        for (var e : rawContributions.entrySet()) {
            contributions.put(e.getKey(),
                totalWeight > 0 ? e.getValue() / totalWeight : 0.0);
        }
        double score = totalWeight == 0
            ? Factor.NEUTRAL
            : ScoreUtils.clamp(Factor.NEUTRAL + sum / totalWeight);
        double coverage = totalWeight == 0 ? 1.0 : availableWeight / totalWeight;
        return new ScoreDetail(score, coverage, availableWeight, totalWeight,
            java.util.List.copyOf(missing), java.util.Map.copyOf(contributions));
    }

    /** 一只股票对某策略的评分明细。 */
    public record ScoreDetail(double score, double coverage,
                              double availableWeight, double totalWeight,
                              java.util.List<Factor> missing,
                              java.util.Map<Factor, Double> contributions) {}


    /** 有多少个因子有真实数据（非缺省填充）。 */
    public int available() { return intensities.size(); }

    /** 便捷构造。 */
    public static StockFactors of(Map<Factor, Double> intensities) {
        return new StockFactors(new EnumMap<>(intensities));
    }
}
