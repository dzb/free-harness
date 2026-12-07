package com.jujin.harness.strategy;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一只股票的完整评分结果。
 *
 * <p>四个维度分 + 三种风格综合分 + 入场时机评分，消费端按需排序。
 */
public record StockScore(
        String code,
        String name,
        String industry,
        double techScore,
        double fundamentalScore,
        double sentimentScore,
        double flowScore,
        double valueScore,
        double momentumScore,
        double garpScore,
        double valuationScore,
        double roadmapStage,  // 路线图阶段 0-80
        double aiguScore,
        double entryTimingScore,  // 入场时机评分 0-100 (AIGU专用)
        /**
         * 同行估值分位所需的原始强度（仅 PE/PB/PS）；给 IndustryScoreNormalizer 用。
         * 旧缓存/测试没有该字段时为空，normalizer 会回退到 valuationScore。
         */
        Map<Factor, Double> valuationFactors,
        /** 策略 id → 可用绝对权重占比（缺失因子按中性计入分母）。 */
        Map<String, Double> scoreCoverage,
        /** 策略 id → 缺失因子名。 */
        Map<String, java.util.List<String>> missingFactors,
        /** 策略 id → 因子名 → 对综合分的贡献点。 */
        Map<String, Map<String, Double>> factorContributions
) {
    public StockScore {
        valuationFactors = valuationFactors == null ? Map.of() : Map.copyOf(valuationFactors);
        scoreCoverage = scoreCoverage == null ? Map.of() : Map.copyOf(scoreCoverage);
        missingFactors = missingFactors == null ? Map.of() : Map.copyOf(missingFactors);
        factorContributions = factorContributions == null ? Map.of() : Map.copyOf(factorContributions);
    }
    /** 兼容 15 参构造（无评分覆盖度诊断）。 */
    public StockScore(String code, String name, String industry,
                      double techScore, double fundamentalScore,
                      double sentimentScore, double flowScore,
                      double valueScore, double momentumScore, double garpScore,
                      double valuationScore, double roadmapStage, double aiguScore,
                      double entryTimingScore, Map<Factor, Double> valuationFactors) {
        this(code, name, industry, techScore, fundamentalScore, sentimentScore, flowScore,
            valueScore, momentumScore, garpScore, valuationScore, roadmapStage, aiguScore,
            entryTimingScore, valuationFactors, Map.of(), Map.of(), Map.of());
    }

    /** 兼容旧构造器: 默认 entryTimingScore = 0。 */
    public StockScore(String code, String name, String industry,
                      double techScore, double fundamentalScore,
                      double sentimentScore, double flowScore,
                      double valueScore, double momentumScore, double garpScore,
                      double valuationScore, double roadmapStage, double aiguScore) {
        this(code, name, industry, techScore, fundamentalScore, sentimentScore, flowScore,
             valueScore, momentumScore, garpScore, valuationScore, roadmapStage, aiguScore, 0,
             Map.of(), Map.of(), Map.of(), Map.of());
    }

    /** 兼容旧构造器: 无原始估值因子。 */
    public StockScore(String code, String name, String industry,
                      double techScore, double fundamentalScore,
                      double sentimentScore, double flowScore,
                      double valueScore, double momentumScore, double garpScore,
                      double valuationScore, double roadmapStage, double aiguScore,
                      double entryTimingScore) {
        this(code, name, industry, techScore, fundamentalScore, sentimentScore, flowScore,
             valueScore, momentumScore, garpScore, valuationScore, roadmapStage, aiguScore,
             entryTimingScore, Map.of(), Map.of(), Map.of(), Map.of());
    }

    /** 按策略名获取对应的综合分。 */
    public double compositeFor(String strategy) {
        if (strategy == null) return valueScore;
        return switch (strategy.toLowerCase()) {
            case "momentum" -> momentumScore;
            case "garp"     -> garpScore;
            case "aigu", "aigu2" -> aiguScore;
            default         -> valueScore;
        };
    }

    /** AIGU 入场时机评分: 优先使用 entryTimingScore, 回退到 aiguScore。 */
    public double entryTimingScore() {
        return entryTimingScore > 0 ? entryTimingScore : aiguScore;
    }

    /** 兼容 17 参构造（无逐因子贡献）。 */
    public StockScore(String code, String name, String industry,
                      double techScore, double fundamentalScore,
                      double sentimentScore, double flowScore,
                      double valueScore, double momentumScore, double garpScore,
                      double valuationScore, double roadmapStage, double aiguScore,
                      double entryTimingScore, Map<Factor, Double> valuationFactors,
                      Map<String, Double> scoreCoverage,
                      Map<String, java.util.List<String>> missingFactors) {
        this(code, name, industry, techScore, fundamentalScore, sentimentScore, flowScore,
            valueScore, momentumScore, garpScore, valuationScore, roadmapStage, aiguScore,
            entryTimingScore, valuationFactors, scoreCoverage, missingFactors, Map.of());
    }

    /** 某策略的可用权重占比（无诊断时返回 1）。 */
    public double coverageFor(String strategy) {
        return scoreCoverage.getOrDefault(strategy, 1.0);
    }

    /** 从评分文件 JSON 还原，保留 coverage/缺项/贡献（旧文件字段缺失时为空）。 */
    public static StockScore fromJson(com.jujin.freeway.commons.json.JsonObject obj) {
        if (obj == null) return null;
        var code = obj.getString("code");
        if (code == null) return null;
        var valuationFactors = new java.util.LinkedHashMap<Factor, Double>();
        var vf = obj.getObject("valuationFactors");
        if (vf != null) {
            for (var key : vf.keySet()) {
                try {
                    Double v = vf.getDouble(key);
                    if (v != null) valuationFactors.put(Factor.valueOf(key), v);
                } catch (Exception ignored) { }
            }
        }
        var coverage = new java.util.LinkedHashMap<String, Double>();
        var cov = obj.getObject("scoreCoverage");
        if (cov != null) for (var key : cov.keySet()) {
            Double v = cov.getDouble(key);
            if (v != null) coverage.put(key, v);
        }
        var missing = new java.util.LinkedHashMap<String, java.util.List<String>>();
        var miss = obj.getObject("missingFactors");
        if (miss != null) for (var key : miss.keySet()) {
            var arr = miss.getArray(key);
            if (arr == null) continue;
            var vals = new java.util.ArrayList<String>();
            for (int i = 0; i < arr.size(); i++) {
                String v = arr.getString(i);
                if (v != null) vals.add(v);
            }
            missing.put(key, java.util.List.copyOf(vals));
        }
        var contributions = new java.util.LinkedHashMap<String, java.util.Map<String, Double>>();
        var contrib = obj.getObject("factorContributions");
        if (contrib != null) for (var key : contrib.keySet()) {
            var inner = contrib.getObject(key);
            if (inner == null) continue;
            var vals = new java.util.LinkedHashMap<String, Double>();
            for (var f : inner.keySet()) {
                Double v = inner.getDouble(f);
                if (v != null) vals.put(f, v);
            }
            contributions.put(key, java.util.Map.copyOf(vals));
        }
        return new StockScore(code, obj.getString("name") != null ? obj.getString("name") : code,
            obj.getString("industry") != null ? obj.getString("industry") : "",
            dbl(obj, "techScore"), dbl(obj, "fundamentalScore"),
            dbl(obj, "sentimentScore"), dbl(obj, "flowScore"),
            dbl(obj, "valueScore"), dbl(obj, "momentumScore"), dbl(obj, "garpScore"),
            dbl(obj, "valuationScore"), dbl(obj, "roadmapStage"), dbl(obj, "aiguScore"),
            dbl(obj, "entryTimingScore"), valuationFactors, coverage, missing, contributions);
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject obj, String key) {
        Double v = obj.getDouble(key);
        return v != null ? v : 0.0;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("name", name);
        m.put("industry", industry);
        m.put("techScore", techScore);
        m.put("fundamentalScore", fundamentalScore);
        m.put("sentimentScore", sentimentScore);
        m.put("flowScore", flowScore);
        m.put("valueScore", valueScore);
        m.put("momentumScore", momentumScore);
        m.put("garpScore", garpScore);
        m.put("valuationScore", valuationScore);
        m.put("roadmapStage", roadmapStage);
        m.put("aiguScore", aiguScore);
        if (!valuationFactors.isEmpty()) {
            var vf = new LinkedHashMap<String, Object>();
            valuationFactors.forEach((k, v) -> vf.put(k.name(), v));
            m.put("valuationFactors", vf);
        }
        if (entryTimingScore > 0) {
            m.put("entryTimingScore", entryTimingScore);
        }
        if (!scoreCoverage.isEmpty()) m.put("scoreCoverage", scoreCoverage);
        if (!missingFactors.isEmpty()) m.put("missingFactors", missingFactors);
        if (!factorContributions.isEmpty()) m.put("factorContributions", factorContributions);
        return m;
    }

    /** 从 StockFactors 一次性构造全维度评分。消除 ScoringSignalProvider/BatchFactorPipeline/BatchScoreEngine 三处重复。 */
    public static StockScore fromFactors(String code, String name, StockFactors factors) {
        return fromFactors(code, name, "", factors);
    }

    /** 从 StockFactors 一次性构造全维度评分（industry 用于行业集中度风控）。 */
    public static StockScore fromFactors(String code, String name, String industry,
                                         StockFactors factors) {
        double tech = factors.get(Factor.MOMENTUM);
        double fund = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
            Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
        double sent = factors.get(Factor.SENTIMENT);
        double flow = factors.get(Factor.FLOW);
        double vs = ScoringProfile.VALUE.score(factors);
        double ms = ScoringProfile.MOMENTUM.score(factors);
        double gs = ScoringProfile.GARP.score(factors);
        double as = ScoringProfile.AIGU.score(factors);
        double valScore = cheapness(factors);
        double roadmap = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;
        var coverage = new java.util.LinkedHashMap<String, Double>();
        var missing = new java.util.LinkedHashMap<String, java.util.List<String>>();
        var contributions = new java.util.LinkedHashMap<String, Map<String, Double>>();
        for (var profile : ScoringProfile.values()) {
            var detail = factors.scoreDetail(profile.weights());
            coverage.put(profile.id(), Math.round(detail.coverage() * 10000) / 10000.0);
            missing.put(profile.id(), detail.missing().stream().map(Enum::name).toList());
            var cm = new java.util.LinkedHashMap<String, Double>();
            detail.contributions().forEach((k, v) ->
                cm.put(k.name(), Math.round(v * 100000) / 100000.0));
            contributions.put(profile.id(), cm);
        }
        return new StockScore(code, name,
            industry != null ? industry : "", tech, fund, sent, flow, vs, ms, gs, valScore,
            roadmap, as, 0, valuationMap(factors), coverage, missing,
            contributions);
    }

    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        for (var x : fs) s += f.get(x);
        return s / fs.length;
    }

    /** 仅提取估值因子，供同行 PE/PB/PS 分位使用。 */
    public static Map<Factor, Double> valuationMap(StockFactors f) {
        var out = new EnumMap<Factor, Double>(Factor.class);
        for (var factor : new Factor[]{Factor.PE, Factor.PB, Factor.PS}) {
            if (f.has(factor)) out.put(factor, f.get(factor));
        }
        return Map.copyOf(out);
    }

    private static double cheapness(StockFactors f) {
        double sum = 0; int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        if (f.has(Factor.PS)) { sum += 100 - f.get(Factor.PS); n++; }
        return n == 0 ? 50 : sum / n;
    }
}
