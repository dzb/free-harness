package com.jujin.harness.factor.score;

import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.factor.dsl.FactorDslParams;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 自定义画像 params 的共享规范化实现（单一真源）。
 *
 * <p>形态：key 全以 {@code custom:} 开头 = per-ref；无 {@code custom:} key = 扁平
 * （同一覆盖 map 作用于画像全部 custom refs）；混用非法。覆盖值只允许 JSON 标量
 * （有限 Number / Boolean / String）。输出按 ref 排序的不可变 per-ref map（内层 key 排序）。
 */
public final class CustomRefParams {

    private CustomRefParams() {}

    /** 完整规范化：带 registry 解析 + 逐 ref DSL 校验（pin / 回测 / 信号源共用）。 */
    public static Map<String, Map<String, Object>> normalize(CustomScoringProfile profile,
                                                             FactorDslRegistry registry,
                                                             Map<String, ?> params) {
        if (profile == null) throw new IllegalArgumentException("profile 不能为空");
        var customRefs = customRefs(profile);
        var raw = topParams(params);
        if (customRefs.isEmpty()) {
            if (!raw.isEmpty()) {
                throw new IllegalArgumentException("画像无 custom 因子，不支持 params");
            }
            return Map.of();
        }
        if (registry == null) {
            throw new IllegalArgumentException("因子注册表未配置，无法校验 custom 因子参数");
        }
        var rawByRef = shape(profile, customRefs, raw);
        var out = new LinkedHashMap<String, Map<String, Object>>();
        for (String ref : customRefs) {
            DslArtifact artifact;
            try {
                artifact = registry.resolve(ref);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("custom 因子不可解析: " + ref, e);
            }
            if (artifact == null) {
                throw new IllegalArgumentException("custom 因子不存在: " + ref);
            }
            if (artifact.status() != DslStatus.VALIDATED
                && artifact.status() != DslStatus.PUBLISHED) {
                throw new IllegalArgumentException("custom 因子不可运行（状态 " + artifact.status()
                    + "）: " + ref);
            }
            String canonicalRef = "custom:" + artifact.id() + "@" + artifact.version();
            if (!canonicalRef.equals(ref)) {
                throw new IllegalArgumentException("custom 因子引用需精确为 " + canonicalRef
                    + ": " + ref);
            }
            var overrides = rawByRef.getOrDefault(ref, Map.of());
            var scalar = scalarOverrides(ref, overrides);
            try {
                FactorDslParams.validate(artifact, scalar);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("custom 因子 " + ref + " 参数非法: "
                    + e.getMessage(), e);
            }
            out.put(ref, Collections.unmodifiableMap(scalar));
        }
        return Collections.unmodifiableMap(out);
    }

    /** 形态规范化（不依赖 registry / DSL 校验；给 cacheKey 等使用）；规则与 normalize 一致。 */
    public static Map<String, Map<String, Object>> normalizeShape(CustomScoringProfile profile,
                                                                  Map<String, ?> params) {
        if (profile == null) throw new IllegalArgumentException("profile 不能为空");
        var customRefs = customRefs(profile);
        var raw = topParams(params);
        if (customRefs.isEmpty()) {
            if (!raw.isEmpty()) {
                throw new IllegalArgumentException("画像无 custom 因子，不支持 params");
            }
            return Map.of();
        }
        var rawByRef = shape(profile, customRefs, raw);
        var out = new LinkedHashMap<String, Map<String, Object>>();
        for (String ref : customRefs) {
            var scalar = scalarOverrides(ref, rawByRef.getOrDefault(ref, Map.of()));
            out.put(ref, Collections.unmodifiableMap(scalar));
        }
        return Collections.unmodifiableMap(out);
    }

    private static List<String> customRefs(CustomScoringProfile profile) {
        var weights = profile.weights() == null ? Map.<String, Double>of() : profile.weights();
        var refs = new ArrayList<String>();
        for (String k : weights.keySet()) if (k != null && k.startsWith("custom:")) refs.add(k);
        Collections.sort(refs);
        return refs;
    }

    /** 顶层 params 校验：key 非空字符串、value 非 null；返回有序副本。 */
    private static Map<String, Object> topParams(Map<String, ?> params) {
        if (params == null || params.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, Object>();
        for (var e : params.entrySet()) {
            if (!(e.getKey() instanceof String k) || k.isBlank()) {
                throw new IllegalArgumentException("params key 必须为非空字符串");
            }
            if (e.getValue() == null) {
                throw new IllegalArgumentException("params 值不能为 null: " + k);
            }
            out.put(k, e.getValue());
        }
        return out;
    }

    /** 形态判定 + 按 ref 映射原始覆盖对象（尚未做标量校验）。 */
    private static Map<String, Map<String, Object>> shape(CustomScoringProfile profile,
                                                          List<String> customRefs,
                                                          Map<String, Object> raw) {
        boolean anyCustom = false, anyFlat = false;
        for (String k : raw.keySet()) {
            if (k.startsWith("custom:")) anyCustom = true; else anyFlat = true;
        }
        if (anyCustom && anyFlat) {
            throw new IllegalArgumentException("params 不能混用 per-ref（custom:*）与扁平参数 key");
        }
        var out = new LinkedHashMap<String, Map<String, Object>>();
        if (anyCustom) {
            for (var e : raw.entrySet()) {
                String ref = e.getKey();
                if (!customRefs.contains(ref)) {
                    throw new IllegalArgumentException("未知 custom ref: " + ref
                        + "（画像 " + profile.id() + " 中不存在）");
                }
                Object v = e.getValue();
                if (v instanceof com.jujin.freeway.commons.json.JsonObject jo) v = jo.toMap();
                if (!(v instanceof Map<?, ?> m)) {
                    throw new IllegalArgumentException("custom 因子 " + ref
                        + " 的参数必须为对象（Map/JSON object），实际: "
                        + v.getClass().getSimpleName());
                }
                var copy = new LinkedHashMap<String, Object>();
                for (var me : m.entrySet()) {
                    if (!(me.getKey() instanceof String k) || k.isBlank()) {
                        throw new IllegalArgumentException("custom 因子 " + ref
                            + " 的参数 key 必须为非空字符串");
                    }
                    copy.put(k, me.getValue());
                }
                out.put(ref, copy);
            }
            for (String ref : customRefs) out.putIfAbsent(ref, Map.of());
        } else {
            for (String ref : customRefs) out.put(ref, raw);
        }
        return out;
    }

    /** 覆盖 map 只允许 JSON 标量；key 排序；NaN/Infinity、null、对象/数组拒绝。 */
    private static LinkedHashMap<String, Object> scalarOverrides(String ref,
                                                                 Map<String, Object> overrides) {
        var sorted = new TreeMap<String, Object>();
        for (var e : overrides.entrySet()) {
            String k = e.getKey();
            if (k == null || k.isBlank()) {
                throw new IllegalArgumentException("custom 因子 " + ref
                    + " 参数非法: key 不能为空");
            }
            Object v = e.getValue();
            if (v == null) {
                throw new IllegalArgumentException("custom 因子 " + ref + " 参数非法: 参数 "
                    + k + " 不能为 null");
            }
            if (v instanceof Number n) {
                if (!Double.isFinite(n.doubleValue())) {
                    throw new IllegalArgumentException("custom 因子 " + ref + " 参数非法: 参数 "
                        + k + " 必须为有限数");
                }
                sorted.put(k, v);
            } else if (v instanceof Boolean || v instanceof String) {
                sorted.put(k, v);
            } else {
                throw new IllegalArgumentException("custom 因子 " + ref
                    + " 参数非法: 参数 " + k + " 仅支持 JSON 标量（不支持 "
                    + v.getClass().getSimpleName() + "）");
            }
        }
        return new LinkedHashMap<>(sorted);
    }
}
