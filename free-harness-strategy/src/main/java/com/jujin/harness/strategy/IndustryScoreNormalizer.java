package com.jujin.harness.strategy;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;

import java.util.ArrayList;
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
        // 用个股估值分（PE/PB cheapness）而不是综合分做同行分位。综合分里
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
        Map<String, Double> medianValuation = new HashMap<>();
        for (var en : groups.entrySet()) {
            if (en.getValue().size() < 5) continue;   // 小组无统计意义
            var vals = en.getValue().stream().map(StockScore::valuationScore).sorted().toList();
            double median = vals.get(vals.size() / 2);
            if (median > 0) medianValuation.put(en.getKey(), median);
        }
        var out = new ArrayList<Map.Entry<StockScore, Double>>(scored.size());
        for (var e : scored) {
            Double median = medianValuation.get(primaryOf.get(e.getKey().code()));
            if (median == null) { out.add(e); continue; }
            double valuation = e.getKey().valuationScore();
            // 只惩罚“相对更贵”的估值；同样估值下质量/成长更高的股票得到相同调整，
            // 不会再被总分中位数反超。估值更高（更便宜）不额外奖励。
            double penalty = valuation < median ? (median - valuation) * 0.10 : 0.0;
            double normalized = Math.max(0, e.getValue() - penalty);
            var s = e.getKey();
            var adjusted = new StockScore(s.code(), s.name(), s.industry(),
                s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore(),
                normalized, s.momentumScore(), s.garpScore(), s.valuationScore(),
                s.roadmapStage(), s.aiguScore(), s.entryTimingScore());
            out.add(new java.util.AbstractMap.SimpleEntry<>(adjusted, normalized));
        }
        return out;
    }
}
