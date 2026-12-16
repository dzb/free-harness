package com.jujin.harness.strategy.spec;

import com.jujin.harness.factor.dsl.DslStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 策略规格（E6/E8）：命名一个“baseStrategy + 可选自定义画像/参数 + 策略参数”的可复用回测配置。
 * 只做配置声明，不执行任意策略逻辑（baseStrategy 委托 StrategyPlugin 插件）。
 * E8：增加 version/status（版本化 + DRAFT/PUBLISHED/DEPRECATED/RETIRED 生命周期）。
 * 构造深拷贝为不可变 Map/List；toJson 返回新的可变深拷贝。
 */
public record StrategySpec(
    String id,
    String name,
    String description,
    String baseStrategy,
    String profileId,
    String profileFingerprint,
    Map<String, Object> params,
    Map<String, Object> strategyParams,
    List<String> tags,
    long createdAt,
    long updatedAt,
    int version,
    DslStatus status
) {
    public StrategySpec {
        id = id == null ? null : id.strip();
        name = name == null ? "" : name;
        description = description == null ? "" : description;
        baseStrategy = baseStrategy == null ? null : baseStrategy.strip();
        profileId = profileId == null || profileId.isBlank() ? null : profileId.strip();
        profileFingerprint = profileFingerprint == null || profileFingerprint.isBlank()
            ? null : profileFingerprint.strip();
        params = freezeMap(params);
        strategyParams = freezeMap(strategyParams);
        if (tags == null) tags = List.of();
        else {
            var copy = new ArrayList<String>();
            for (String t : tags) {
                if (t == null) throw new IllegalArgumentException("tag 不能为 null");
                copy.add(t);
            }
            tags = List.copyOf(copy);
        }
        if (status == null) status = DslStatus.DRAFT;
    }

    /** 兼容 E6 的 11 参构造：默认 version=1 / DRAFT。 */
    public StrategySpec(String id, String name, String description, String baseStrategy,
                        String profileId, String profileFingerprint,
                        Map<String, Object> params, Map<String, Object> strategyParams,
                        List<String> tags, long createdAt, long updatedAt) {
        this(id, name, description, baseStrategy, profileId, profileFingerprint, params,
            strategyParams, tags, createdAt, updatedAt, 1, DslStatus.DRAFT);
    }

    public StrategySpec withVersion(int nextVersion) {
        return new StrategySpec(id, name, description, baseStrategy, profileId,
            profileFingerprint, params, strategyParams, tags, createdAt, updatedAt,
            nextVersion, status);
    }

    public StrategySpec withStatus(DslStatus next) {
        return withStatus(next, System.currentTimeMillis());
    }

    public StrategySpec withStatus(DslStatus next, long now) {
        return new StrategySpec(id, name, description, baseStrategy, profileId,
            profileFingerprint, params, strategyParams, tags, createdAt, now, version, next);
    }

    /** 深拷贝为不可变（Map/Iterable 递归；保持插入顺序）。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> freezeMap(Map<String, ?> src) {
        if (src == null || src.isEmpty()) return Map.of();
        var out = new LinkedHashMap<String, Object>();
        for (var e : src.entrySet()) {
            if (e.getKey() == null) throw new IllegalArgumentException("参数 key 不能为空");
            out.put(String.valueOf(e.getKey()), freezeValue(e.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object freezeValue(Object v) {
        if (v == null) return null;
        if (v instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) {
                if (e.getKey() == null) throw new IllegalArgumentException("参数 key 不能为空");
                out.put(String.valueOf(e.getKey()), freezeValue(e.getValue()));
            }
            return Collections.unmodifiableMap(out);
        }
        if (v instanceof Iterable<?> it) {
            var list = new ArrayList<Object>();
            for (Object o : it) list.add(freezeValue(o));
            return Collections.unmodifiableList(list);
        }
        if (v.getClass().isArray()) {
            var list = new ArrayList<Object>();
            int n = java.lang.reflect.Array.getLength(v);
            for (int i = 0; i < n; i++) list.add(freezeValue(java.lang.reflect.Array.get(v, i)));
            return Collections.unmodifiableList(list);
        }
        return v;
    }

    /** 新的可变深拷贝（toJson 使用，内部不可变结构不外泄）。 */
    private static Object mutableCopy(Object v) {
        if (v instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), mutableCopy(e.getValue()));
            return out;
        }
        if (v instanceof Iterable<?> it) {
            var list = new ArrayList<Object>();
            for (Object o : it) list.add(mutableCopy(o));
            return list;
        }
        if (v.getClass().isArray()) {
            var list = new ArrayList<Object>();
            int n = java.lang.reflect.Array.getLength(v);
            for (int i = 0; i < n; i++) list.add(mutableCopy(java.lang.reflect.Array.get(v, i)));
            return list;
        }
        return v;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("version", version);
        m.put("status", status == null ? DslStatus.DRAFT.wire() : status.wire());
        m.put("name", name);
        m.put("description", description);
        m.put("baseStrategy", baseStrategy);
        m.put("profileId", profileId);
        m.put("profileFingerprint", profileFingerprint);
        m.put("params", mutableCopy(params));
        m.put("strategyParams", mutableCopy(strategyParams));
        m.put("tags", new ArrayList<>(tags));
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);
        return m;
    }

    /** 从 Map 还原（旧文件缺 version/status 默认 v1/PUBLISHED；损坏/缺必填返回 null）。 */
    public static StrategySpec fromMap(Map<String, Object> m) {
        if (m == null) return null;
        try {
            Object id = m.get("id");
            Object base = m.get("baseStrategy");
            if (!(id instanceof String ids) || ids.isBlank()) return null;
            if (!(base instanceof String bs) || bs.isBlank()) return null;
            // 严格类型校验（HTTP 客户端错误类型必须 400，不做隐式字符串化）
            if (m.get("name") != null && !(m.get("name") instanceof String)) return null;
            if (m.get("description") != null && !(m.get("description") instanceof String)) return null;
            if (m.get("profileId") != null && !(m.get("profileId") instanceof String)) return null;
            if (m.get("profileFingerprint") != null
                && !(m.get("profileFingerprint") instanceof String)) return null;
            if (m.get("params") != null && !(m.get("params") instanceof Map<?, ?>)) return null;
            if (m.get("strategyParams") != null
                && !(m.get("strategyParams") instanceof Map<?, ?>)) return null;
            List<String> tags = new ArrayList<>();
            if (m.get("tags") != null) {
                if (!(m.get("tags") instanceof Iterable<?> it)) return null;
                for (Object o : it) {
                    if (!(o instanceof String t)) return null;
                    tags.add(t);
                }
            }
            if (m.get("version") != null && !(m.get("version") instanceof Number)) return null;
            if (m.get("createdAt") != null && !(m.get("createdAt") instanceof Number)) return null;
            if (m.get("updatedAt") != null && !(m.get("updatedAt") instanceof Number)) return null;
            if (m.get("status") != null && !(m.get("status") instanceof String)) return null;
            Map<String, Object> params = mapOfStrict(m.get("params"));
            Map<String, Object> sp = mapOfStrict(m.get("strategyParams"));
            int version = 1;
            if (m.get("version") != null) {
                if (!(m.get("version") instanceof Number n)) return null;
                double dv = n.doubleValue();
                if (!Double.isFinite(dv) || dv != Math.rint(dv) || dv < 1 || dv > Integer.MAX_VALUE) {
                    return null;
                }
                version = (int) dv;
            }
            DslStatus status;
            if (m.get("status") == null || String.valueOf(m.get("status")).isBlank()) {
                status = DslStatus.PUBLISHED;
            } else {
                var parsed = DslStatus.parse(String.valueOf(m.get("status")));
                if (!isStrategyStatus(parsed)) return null;
                status = parsed;
            }
            return new StrategySpec(
                ids,
                m.get("name") == null ? "" : String.valueOf(m.get("name")),
                m.get("description") == null ? "" : String.valueOf(m.get("description")),
                bs,
                m.get("profileId") == null ? null : String.valueOf(m.get("profileId")),
                m.get("profileFingerprint") == null ? null
                    : String.valueOf(m.get("profileFingerprint")),
                params, sp, tags,
                m.get("createdAt") instanceof Number n ? n.longValue() : 0L,
                m.get("updatedAt") instanceof Number n ? n.longValue() : 0L,
                version, status);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> mapOfStrict(Object o) {
        if (!(o instanceof Map<?, ?> m)) return Map.of();
        var out = new LinkedHashMap<String, Object>();
        for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
        return out;
    }

    /** 策略合法生命周期状态（E8）：DRAFT/PUBLISHED/DEPRECATED/RETIRED。 */
    public static boolean isStrategyStatus(DslStatus st) {
        return st == DslStatus.DRAFT || st == DslStatus.PUBLISHED
            || st == DslStatus.DEPRECATED || st == DslStatus.RETIRED;
    }

    /** 形状校验（不依赖 registry）：id/name/description/tags/baseStrategy/strategyParams 标量。失败抛 IAE。 */
    public static void validateShape(StrategySpec s) {
        if (s == null) throw new IllegalArgumentException("spec 不能为空");
        if (s.id() == null || !s.id().matches("[a-z][a-z0-9_-]{1,63}")) {
            throw new IllegalArgumentException("id 必须是 [a-z][a-z0-9_-]{1,63}");
        }
        if (s.version() < 1) throw new IllegalArgumentException("version 必须 >= 1");
        if (!isStrategyStatus(s.status())) {
            throw new IllegalArgumentException("status 非法: " + s.status());
        }
        if (s.name() == null || s.name().isBlank() || s.name().length() > 80) {
            throw new IllegalArgumentException("name 长度需在 1-80");
        }
        if (s.description() != null && s.description().length() > 500) {
            throw new IllegalArgumentException("description 不能超过 500 字符");
        }
        if (s.tags() != null) {
            if (s.tags().size() > 10) throw new IllegalArgumentException("tags 不能超过 10 个");
            for (String t : s.tags()) {
                if (t == null || t.isBlank() || t.length() > 32) {
                    throw new IllegalArgumentException("tag 长度需在 1-32");
                }
            }
        }
        if (s.baseStrategy() == null || s.baseStrategy().isBlank()) {
            throw new IllegalArgumentException("baseStrategy 必填");
        }
        for (var e : s.strategyParams().entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (!StrategyRegistry.STRATEGY_PARAM_KEYS.contains(k)) {
                throw new IllegalArgumentException("未知策略参数: " + k);
            }
            if (v == null) throw new IllegalArgumentException("策略参数不能为 null: " + k);
            if (v instanceof Number n) {
                if (!Double.isFinite(n.doubleValue())) {
                    throw new IllegalArgumentException("策略参数必须为有限数: " + k);
                }
            } else if (!(v instanceof Boolean || v instanceof String)) {
                throw new IllegalArgumentException("策略参数必须是有限数/布尔/字符串: " + k);
            }
        }
    }
}
