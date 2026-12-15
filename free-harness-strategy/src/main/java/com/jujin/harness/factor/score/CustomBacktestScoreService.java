package com.jujin.harness.factor.score;

import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.strategy.StockFactors;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义因子回测评分核心（E5b）。scoreAsOf 严格读取 asOf 当日面板，partial 缺值不参与；
 * cacheKey 隔离 profile/ref 指纹/params/universe/codes/limit/asOf/dataRevision。
 */
public final class CustomBacktestScoreService {

    private CustomBacktestScoreService() {}

    /** 按 code/asOf 取内置 StockFactors（由回测/信号提供方实现）。 */
    public interface CodeFactors {
        StockFactors factors(String code, LocalDate asOf);
    }

    public record BacktestScoreRequest(
        LocalDate asOf,
        CustomScoringProfile profile,
        List<String> codes,
        String universe,
        Map<String, Object> params,
        int limit
    ) {
        public BacktestScoreRequest {
            if (codes != null) {
                for (String code : codes) {
                    if (code == null) throw new IllegalArgumentException("codes 不能包含 null");
                }
            }
            codes = codes == null ? List.of() : List.copyOf(codes);
            if (params != null) {
                for (var e : params.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) {
                        throw new IllegalArgumentException("params 不能包含 null key/value");
                    }
                }
            }
            params = params == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(params));
        }

        /** 兼容 4 参调用：params 空、limit=0（不限）。 */
        public BacktestScoreRequest(LocalDate asOf, CustomScoringProfile profile,
                                    List<String> codes, String universe) {
            this(asOf, profile, codes, universe, Map.of(), 0);
        }
    }

    public static List<CustomStockScore> scoreAsOf(BacktestScoreRequest req,
                                                   CodeFactors factors,
                                                   CustomFactorScorer scorer,
                                                   CustomFactorPanelStore panels) {
        if (req == null || req.profile() == null || factors == null || scorer == null) {
            throw new IllegalArgumentException("scoreAsOf 参数不能为空");
        }
        if (req.asOf() == null
            || req.asOf().isAfter(com.jujin.harness.market.TimeUtils.nowCn())) {
            throw new IllegalArgumentException("asOf 不能为空或晚于今天");
        }
        if (req.limit() < 0) throw new IllegalArgumentException("limit 不能为负");
        if (req.profile().weights() == null || req.profile().weights().isEmpty()) {
            throw new IllegalArgumentException("profile weights 不能为空");
        }
        for (String code : req.codes()) {
            if (code == null) throw new IllegalArgumentException("codes 不能包含 null");
        }
        var codes = req.codes().stream().filter(c -> !c.isBlank()).distinct().toList();
        if (codes.isEmpty()) return List.of();
        String universe = normalizeUniverse(req.universe());
        var customRefs = req.profile().weights().keySet().stream()
            .filter(k -> k.startsWith("custom:")).sorted().toList();
        Map<String, Map<String, Object>> effectiveParams;
        if (customRefs.isEmpty()) {
            effectiveParams = CustomRefParams.normalize(req.profile(), null, req.params());
        } else {
            if (panels == null) {
                throw new IllegalArgumentException("profile 含 custom 因子但 panels 未提供");
            }
            if (panels.registry() == null) {
                throw new IllegalArgumentException("自定义因子面板缺少 registry，无法校验 params");
            }
            effectiveParams = CustomRefParams.normalize(req.profile(), panels.registry(),
                req.params());
        }
        var panelMaps = new LinkedHashMap<String, Map<String, Double>>();
        if (!customRefs.isEmpty()) {
            for (String ref : customRefs) {
                var key = panels.key(ref, effectiveParams.getOrDefault(ref, Map.of()), universe);
                panelMaps.put(ref, panels.read(key, req.asOf().toString()));
            }
        }
        var out = new ArrayList<CustomStockScore>();
        for (String code : codes) {
            var sf = factors.factors(code, req.asOf());
            if (sf == null) continue;
            var customValues = new LinkedHashMap<String, Double>();
            boolean missing = false;
            for (String ref : customRefs) {
                Double v = panelMaps.getOrDefault(ref, Map.of()).get(code);
                if (v == null) { missing = true; break; }
                customValues.put(ref, v);
            }
            if (missing) continue;
            var score = scorer.score(sf, customValues, req.profile());
            if (score.coverage() < 1.0) continue;   // partial 不参与回测排名
            out.add(new CustomStockScore(code, code, score.score(), score.coverage(),
                score.missing()));
        }
        out.sort((a, b) -> Double.compare(b.score(), a.score()));
        if (req.limit() > 0 && out.size() > req.limit()) {
            return List.copyOf(out.subList(0, req.limit()));
        }
        return List.copyOf(out);
    }

    /** params 统一规范化（带 registry + 逐 ref DSL 校验）；禁止绕过校验的公共重载。 */
    public static Map<String, Map<String, Object>> paramsByRef(CustomScoringProfile profile,
                                                               com.jujin.harness.factor.dsl.FactorDslRegistry registry,
                                                               Map<String, ?> params) {
        return CustomRefParams.normalize(profile, registry, params);
    }

    static String normalizeUniverse(String universe) {
        if (universe == null || universe.isBlank()) return "CN";
        return universe.strip().toUpperCase(java.util.Locale.ROOT);
    }

    /** 兼容 4 参：空 params + CN。 */
    public static String cacheKey(CustomScoringProfile profile,
                                  Map<String, String> refFingerprints,
                                  LocalDate asOf,
                                  String dataRevision) {
        return cacheKey(profile, refFingerprints, Map.of(), "CN", asOf, dataRevision);
    }

    /**
     * 缓存 key：profile 权重、ref 指纹、params、universe、asOf、dataRevision 全维度；
     * 稳定 canonical 序列化 + SHA-256（长度前缀避免分隔符碰撞，区分 null 与空串）。
     */
    public static String cacheKey(CustomScoringProfile profile,
                                  Map<String, String> refFingerprints,
                                  Map<String, ?> params,
                                  String universe,
                                  LocalDate asOf,
                                  String dataRevision) {
        return cacheKey(profile, refFingerprints, params, universe, null, 0, asOf, dataRevision);
    }

    /** 结果列表缓存 key：额外隔离 codes/limit；codes=null 表示全市场。 */
    public static String cacheKey(CustomScoringProfile profile,
                                  Map<String, String> refFingerprints,
                                  Map<String, ?> params,
                                  String universe,
                                  List<String> codes,
                                  int limit,
                                  LocalDate asOf,
                                  String dataRevision) {
        if (profile == null) throw new IllegalArgumentException("profile 不能为空");
        if (limit < 0) throw new IllegalArgumentException("limit 不能为负");
        if (profile.weights() == null || profile.weights().isEmpty()) {
            throw new IllegalArgumentException("profile weights 不能为空");
        }
        if (asOf == null || asOf.isAfter(com.jujin.harness.market.TimeUtils.nowCn())) {
            throw new IllegalArgumentException("asOf 不能为空或晚于今天");
        }
        if (refFingerprints == null) {
            throw new IllegalArgumentException("refFingerprints 不能为空");
        }
        Map<String, Map<String, Object>> normalizedParams =
            CustomRefParams.normalizeShape(profile, params);
        Map<String, String> fps = refFingerprints;
        for (var fp : fps.entrySet()) {
            if (fp.getKey() == null || fp.getValue() == null || fp.getValue().isBlank()) {
                throw new IllegalArgumentException("refFingerprints 不能包含 null/空白");
            }
        }
        for (String key : profile.weights().keySet()) {
            if (key != null && key.startsWith("custom:")) {
                String val = fps.get(key);
                if (val == null || val.isBlank()) {
                    throw new IllegalArgumentException("缺少 custom ref 指纹: " + key);
                }
            }
        }
        var sb = new StringBuilder();
        field(sb, "profile", profile.id());
        var w = profile.weights().entrySet().stream()
            .sorted(Map.Entry.comparingByKey()).toList();
        sb.append("weights:").append(w.size()).append('[');
        for (var e : w) {
            field(sb, "k", e.getKey());
            sb.append("v:").append(e.getValue() == null ? "n"
                : Double.toString(e.getValue())).append(';');
        }
        sb.append(']');
        var refs = fps.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        sb.append("refs:").append(refs.size()).append('[');
        for (var e : refs) {
            field(sb, "k", e.getKey());
            field(sb, "v", e.getValue());
        }
        sb.append(']');
        field(sb, "params", canonical(normalizedParams));
        field(sb, "universe", normalizeUniverse(universe));
        field(sb, "asOf", asOf == null ? null : asOf.toString());
        field(sb, "rev", dataRevision);
        if (codes == null) {
            field(sb, "codes", "*");
        } else {
            var normalized = codes.stream()
                .map(c -> c == null ? "" : c)
                .filter(c -> !c.isBlank()).distinct().sorted().toList();
            var cb = new StringBuilder();
            for (String code : normalized) field(cb, "c", code);
            field(sb, "codes", cb.toString());
        }
        field(sb, "limit", Integer.toString(limit));
        return "sha256:" + sha256(sb.toString());
    }

    /** 长度前缀字段：区分 null 与空串，避免任意分隔符碰撞。 */
    private static void field(StringBuilder sb, String name, String value) {
        sb.append(name).append(':');
        if (value == null) sb.append("null;");
        else sb.append(value.length()).append(':').append(value).append(';');
    }

    private static String canonical(Object value) {
        if (value == null) return "null";
        if (value instanceof Map<?, ?> m) {
            var entries = new ArrayList<Map.Entry<?, ?>>(m.entrySet());
            entries.sort((a, b) -> canonical(a.getKey()).compareTo(canonical(b.getKey())));
            var sb = new StringBuilder("map{").append(entries.size()).append(':');
            for (var e : entries) {
                field(sb, "k", canonical(e.getKey()));
                field(sb, "v", canonical(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (value instanceof java.util.Set<?> set) {
            var items = new ArrayList<String>();
            for (Object o : set) items.add(canonical(o));
            java.util.Collections.sort(items);
            var sb = new StringBuilder("set[");
            for (String item : items) field(sb, "i", item);
            return sb.append(']').toString();
        }
        if (value instanceof Iterable<?> it) {
            var sb = new StringBuilder("list[");
            for (Object o : it) field(sb, "i", canonical(o));
            return sb.append(']').toString();
        }
        if (value.getClass().isArray()) {
            var sb = new StringBuilder("array[");
            int n = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < n; i++) field(sb, "i", canonical(java.lang.reflect.Array.get(value, i)));
            return sb.append(']').toString();
        }
        if (value instanceof Number n) return "num:" + n;
        if (value instanceof Boolean b) return "bool:" + b;
        return "str:" + value;
    }

    private static String sha256(String text) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
