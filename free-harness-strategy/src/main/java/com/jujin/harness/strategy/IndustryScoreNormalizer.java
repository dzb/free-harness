package com.jujin.harness.strategy;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 行业内标准化 — 同行业内的 PE/PB 才有可比性（银行 5x 和芯片 50x 不可直接比较）。
 *
 * <p>按主概念标签分组取中位数；偏离中位数 +15% 以上的部分按超额的 50% 打折，
 * 并同步改写 {@link StockScore#valueScore} —— 排名分与价值分必须同一口径，
 * 否则会出现"排名第1但价值分低于退出阈值"的伪冲突。低于中位数不加分
 * （价值逆向只惩罚相对贵，不奖励相对便宜）。
 *
 * <p>顺序管线（ScoringSignalProvider）与批量管线（BatchFactorPipeline）共用，
 * 价值策略回测与实时排名同一口径。
 */
public final class IndustryScoreNormalizer {

    private IndustryScoreNormalizer() {}

    /**
     * 组内标准化，返回新列表（输入不修改）。
     *
     * @param scored 待排名的 (分数, 综合分) 条目
     * @param tagFn  code → 概念标签（首个为主行业）
     */
    public static List<Map.Entry<StockScore, Double>> normalize(
            List<Map.Entry<StockScore, Double>> scored,
            Function<String, List<String>> tagFn) {
        // 用个股估值分（PE/PB/PS cheapness）而不是综合分做同行分位。综合分里
        // 已包含 ROE/成长等质量因素，拿总分中位数惩罚高分股票会把“质量更好的
        // 同行”误伤成“更贵”，甚至让 90 分排到 75 分之后（审计 F2）。
        Map<String, List<StockScore>> groups = new HashMap<>();
        Map<String, String> primaryOf = new HashMap<>();
        for (var e : scored) {
            var tags = tagFn.apply(e.getKey().code());
            if (tags == null || tags.isEmpty()) continue;
            String primary = tags.get(0);
            primaryOf.put(e.getKey().code(), primary);
            groups.computeIfAbsent(primary, k -> new ArrayList<>()).add(e.getKey());
        }

        // 每个行业分别算 PE/PB/PS 的横向分位；三个估值因子独立，不先合成分数。
        Map<String, Map<Factor, List<Double>>> factorValues = new HashMap<>();
        for (var group : groups.entrySet()) {
            if (group.getValue().size() < 5) continue;
            var byFactor = new EnumMap<Factor, List<Double>>(Factor.class);
            for (var s : group.getValue()) {
                for (var factor : List.of(Factor.PE, Factor.PB, Factor.PS)) {
                    Double v = s.valuationFactors().get(factor);
                    if (v != null && Double.isFinite(v)) {
                        byFactor.computeIfAbsent(factor, k -> new ArrayList<>()).add(v);
                    }
                }
            }
            for (var vals : byFactor.values()) vals.sort(Double::compareTo);
            if (!byFactor.isEmpty()) factorValues.put(group.getKey(), byFactor);
        }

        Map<String, Double> medianValuation = new HashMap<>();
        for (var en : groups.entrySet()) {
            if (en.getValue().size() < 5) continue;
            var vals = en.getValue().stream().map(StockScore::valuationScore).sorted().toList();
            double median = vals.get(vals.size() / 2);
            if (median > 0) medianValuation.put(en.getKey(), median);
        }

        var out = new ArrayList<Map.Entry<StockScore, Double>>(scored.size());
        for (var e : scored) {
            String primary = primaryOf.get(e.getKey().code());
            if (primary == null) { out.add(e); continue; }
            double penalty = valuationPenalty(e.getKey(), factorValues.get(primary),
                medianValuation.get(primary));
            double normalized = Math.max(0, e.getValue() - penalty);
            var s = e.getKey();
            var adjusted = new StockScore(s.code(), s.name(), s.industry(),
                s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore(),
                normalized, s.momentumScore(), s.garpScore(), s.valuationScore(),
                s.roadmapStage(), s.aiguScore(), s.entryTimingScore(), s.valuationFactors(),
                s.scoreCoverage(), s.missingFactors(), s.factorContributions());
            out.add(new java.util.AbstractMap.SimpleEntry<>(adjusted, normalized));
        }
        return out;
    }

    /**
     * PE/PB/PS 三个独立分位中“相对同行更贵”的平均超额乘以 10：
     * 分位是 0（最便宜）到 1（最贵），只有高于中位数才扣分，最多扣 5 分。
     * 没有原始估值因子时退回旧的 valuationScore 相对中位数。
     */
    private static double valuationPenalty(StockScore s, Map<Factor, List<Double>> values,
                                           Double fallbackMedian) {
        if (values != null && !values.isEmpty()) {
            double sum = 0;
            int n = 0;
            for (var en : values.entrySet()) {
                Double v = s.valuationFactors().get(en.getKey());
                if (v == null || !Double.isFinite(v) || en.getValue().size() < 2) continue;
                int below = 0;
                for (double x : en.getValue()) {
                    if (x < v) below++;
                    else if (x == v) below += 0;   // ties share the lower position
                }
                double percentile = (double) below / (en.getValue().size() - 1);
                sum += Math.max(0, percentile - 0.5);
                n++;
            }
            if (n > 0) return Math.min(5.0, sum / n * 10.0);
        }
        double valuation = s.valuationScore();
        return fallbackMedian != null && valuation < fallbackMedian
            ? Math.min(5.0, (fallbackMedian - valuation) * 0.10) : 0;
    }
}
