package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single StockScore JSON contract: field names, optional-map encoding, strict cache
 * validation. JSONL score caches, DuckDB-backed score caches, export fixtures and
 * tests all decode through this class.
 */
public final class StockScoreCodec {

    private StockScoreCodec() {}

    /** Required numeric score fields in both cache backends. */
    private static final List<String> REQUIRED_NUMERIC = List.of(
        "techScore", "fundamentalScore", "sentimentScore", "flowScore", "valueScore",
        "momentumScore", "garpScore", "valuationScore", "aiguScore");

    /** Decode JSON. strict=true rejects absent/non-finite core scores (cache path). */
    public static StockScore fromJson(JsonObject obj, boolean strict) {
        if (obj == null) return null;
        var code = obj.getString("code");
        if (code == null || code.isBlank()) return null;
        if (strict) {
            for (String ck : REQUIRED_NUMERIC) {
                Object cv = obj.get(ck);
                if (!(cv instanceof Number n) || !Double.isFinite(n.doubleValue())) {
                    throw new IllegalArgumentException("核心分字段缺失/非数字: " + ck);
                }
            }
            for (String optional : List.of("roadmapStage", "entryTimingScore")) {
                Object ov = obj.get(optional);
                if (ov != null && (!(ov instanceof Number n)
                        || !Double.isFinite(n.doubleValue()))) {
                    throw new IllegalArgumentException(optional + " 非有限数字");
                }
            }
        }
        var valuationFactors = new LinkedHashMap<Factor, Double>();
        var vf = obj.getObject("valuationFactors");
        if (vf != null) {
            for (var key : vf.keySet()) {
                try {
                    Double v = vf.getDouble(key);
                    if (v != null) valuationFactors.put(Factor.valueOf(key), v);
                } catch (Exception ignored) { }
            }
        }
        var coverage = new LinkedHashMap<String, Double>();
        var cov = obj.getObject("scoreCoverage");
        if (cov != null) for (var key : cov.keySet()) {
            Double v = cov.getDouble(key);
            if (v != null) coverage.put(key, v);
        }
        var missing = new LinkedHashMap<String, List<String>>();
        var miss = obj.getObject("missingFactors");
        if (miss != null) for (var key : miss.keySet()) {
            var arr = miss.getArray(key);
            if (arr == null) continue;
            var vals = new ArrayList<String>();
            for (int i = 0; i < arr.size(); i++) {
                String v = arr.getString(i);
                if (v != null) vals.add(v);
            }
            missing.put(key, List.copyOf(vals));
        }
        var contributions = new LinkedHashMap<String, Map<String, Double>>();
        var contrib = obj.getObject("factorContributions");
        if (contrib != null) for (var key : contrib.keySet()) {
            var inner = contrib.getObject(key);
            if (inner == null) continue;
            var vals = new LinkedHashMap<String, Double>();
            for (var f : inner.keySet()) {
                Double v = inner.getDouble(f);
                if (v != null) vals.put(f, v);
            }
            contributions.put(key, Map.copyOf(vals));
        }
        return new StockScore(code, obj.getString("name") != null ? obj.getString("name") : code,
            obj.getString("industry") != null ? obj.getString("industry") : "",
            dbl(obj, "techScore"), dbl(obj, "fundamentalScore"),
            dbl(obj, "sentimentScore"), dbl(obj, "flowScore"),
            dbl(obj, "valueScore"), dbl(obj, "momentumScore"), dbl(obj, "garpScore"),
            dbl(obj, "valuationScore"), dbl(obj, "roadmapStage"), dbl(obj, "aiguScore"),
            dbl(obj, "entryTimingScore"), valuationFactors, coverage, missing, contributions);
    }

    private static double dbl(JsonObject obj, String key) {
        Double v = obj.getDouble(key);
        return v != null ? v : 0.0;
    }

    public static Map<String, Object> toMap(StockScore s) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", s.code());
        m.put("name", s.name());
        m.put("industry", s.industry());
        m.put("techScore", s.techScore());
        m.put("fundamentalScore", s.fundamentalScore());
        m.put("sentimentScore", s.sentimentScore());
        m.put("flowScore", s.flowScore());
        m.put("valueScore", s.valueScore());
        m.put("momentumScore", s.momentumScore());
        m.put("garpScore", s.garpScore());
        m.put("valuationScore", s.valuationScore());
        m.put("roadmapStage", s.roadmapStage());
        m.put("aiguScore", s.aiguScore());
        if (!s.valuationFactors().isEmpty()) {
            var vf = new LinkedHashMap<String, Object>();
            s.valuationFactors().forEach((k, v) -> vf.put(k.name(), v));
            m.put("valuationFactors", vf);
        }
        if (s.entryTimingScore() > 0) m.put("entryTimingScore", s.entryTimingScore());
        if (!s.scoreCoverage().isEmpty()) m.put("scoreCoverage", s.scoreCoverage());
        if (!s.missingFactors().isEmpty()) m.put("missingFactors", s.missingFactors());
        if (!s.factorContributions().isEmpty()) m.put("factorContributions", s.factorContributions());
        return m;
    }
}
