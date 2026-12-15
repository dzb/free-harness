package com.jujin.harness.factor.score;

import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 自定义画像 pin（E5b-2）：profile 权重 + 按 ref 的规范参数 + custom ref 版本/源码 hash/状态快照。
 *
 * <p>params 经 {@link CustomRefParams#normalize} 统一规范化/校验（per-ref 或扁平输入），
 * 快照不可变深拷贝；toJson 每次返回新副本。
 */
public final class CustomProfilePin {

    private final String profileId;
    private final String fingerprint;
    private final Map<String, Map<String, Object>> paramsByRef;
    private final Map<String, Double> weights;
    private final List<Map<String, Object>> refs;

    private CustomProfilePin(String profileId, String fingerprint,
                             Map<String, Map<String, Object>> paramsByRef,
                             Map<String, Double> weights,
                             List<Map<String, Object>> refs) {
        this.profileId = profileId;
        this.fingerprint = fingerprint;
        this.paramsByRef = paramsByRef;
        this.weights = Collections.unmodifiableMap(new LinkedHashMap<>(weights));
        this.refs = List.copyOf(refs);
    }

    public static CustomProfilePin of(CustomScoringProfile profile, FactorDslRegistry registry) {
        return of(profile, registry, Map.of());
    }

    public static CustomProfilePin of(CustomScoringProfile profile, FactorDslRegistry registry,
                                      Map<String, ?> params) {
        if (profile == null || registry == null) {
            throw new IllegalArgumentException("profile/registry 不能为空");
        }
        try {
            CustomScoringProfileStore.validate(profile);
        } catch (IllegalArgumentException e) {
            String refs = profile.weights() == null ? "" : String.join(", ",
                new TreeMap<>(profile.weights()).keySet().stream()
                    .filter(k -> k != null && k.startsWith("custom:")).toList());
            throw new IllegalArgumentException(refs.isEmpty() ? e.getMessage()
                : e.getMessage() + "；custom refs: " + refs, e);
        }
        var weights = new LinkedHashMap<String, Double>();
        new TreeMap<>(profile.weights()).forEach(weights::put);
        Map<String, Map<String, Object>> normalized = CustomRefParams.normalize(profile, registry,
            params);

        var refs = new ArrayList<Map<String, Object>>();
        for (var entry : normalized.entrySet()) {
            String ref = entry.getKey();
            DslArtifact artifact = registry.resolve(ref);
            Map<String, Object> overrides = entry.getValue();
            var m = new LinkedHashMap<String, Object>();
            m.put("ref", ref);
            m.put("version", artifact.version());
            m.put("sourceHash", artifact.sourceHash());
            m.put("dslVersion", artifact.dslVersion());
            m.put("fieldRegistry", artifact.fieldRegistry());
            m.put("paramsHash", CustomFactorPanelStore.paramsHash(overrides));
            m.put("status", artifact.status().name());
            refs.add(Collections.unmodifiableMap(m));
        }
        return new CustomProfilePin(profile.id(),
            CustomScoringProfileStore.fingerprint(profile), normalized, weights, refs);
    }

    public String profileId() { return profileId; }
    public String fingerprint() { return fingerprint; }
    /** 规范化 per-ref 参数快照（profile 全部 custom refs；不可变）。 */
    public Map<String, Map<String, Object>> paramsByRef() { return paramsByRef; }
    /** 兼容入口：返回 per-ref 快照。 */
    public Map<String, Map<String, Object>> params() { return paramsByRef; }
    public Map<String, Double> weights() { return weights; }
    public List<Map<String, Object>> refs() { return refs; }

    /** 稳定序列化快照（每次返回新的深拷贝）：profileId/fingerprint/params(per-ref)/weights/refs。 */
    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("profileId", profileId);
        m.put("fingerprint", fingerprint);
        var p = new LinkedHashMap<String, Object>();
        for (var e : paramsByRef.entrySet()) p.put(e.getKey(), new LinkedHashMap<>(e.getValue()));
        m.put("params", p);
        m.put("weights", new LinkedHashMap<>(weights));
        var list = new ArrayList<Map<String, Object>>();
        for (var r : refs) list.add(new LinkedHashMap<>(r));
        m.put("refs", list);
        return m;
    }
}
