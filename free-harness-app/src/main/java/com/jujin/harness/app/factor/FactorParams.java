package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 回测 / 筛选 / 工具共用的 params 解析（单一口径）：
 * 接受 null、Map、JsonObject 或 JSON 对象字符串；空/缺省 = 空 map；
 * 非对象、非法 JSON、null/空 key、null 值、非有限数值 → IllegalArgumentException（HTTP 400）。
 * 形态（扁平/per-ref/混用）与逐 ref DSL 校验由 {@code CustomRefParams.normalize} 负责。
 */
public final class FactorParams {

    private FactorParams() {}

    public static Map<String, Object> parse(Object raw) {
        if (raw == null) return Map.of();
        Object v = raw;
        if (v instanceof String str) {
            if (str.isBlank()) return Map.of();
            String trimmed = str.strip();
            if (!trimmed.startsWith("{")) {
                throw new IllegalArgumentException("params 必须为 JSON 对象");
            }
            try {
                var parsed = JsonUtils.parseObject(trimmed);
                if (parsed == null) throw new IllegalArgumentException("params 必须为 JSON 对象");
                v = parsed;
            } catch (IllegalArgumentException bad) {
                throw bad;
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("params JSON 非法: " + e.getMessage(), e);
            }
        }
        if (v instanceof JsonObject jo) v = jo.toMap();
        if (!(v instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("params 必须为 JSON 对象");
        }
        var out = new TreeMap<String, Object>();
        for (var e : m.entrySet()) {
            if (!(e.getKey() instanceof String k) || k.isBlank()) {
                throw new IllegalArgumentException("params key 必须为非空字符串");
            }
            out.put(k, checkValue(e.getValue(), "params." + k));
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(out));
    }

    private static Object checkValue(Object v, String path) {
        if (v == null) throw new IllegalArgumentException(path + " 不能为 null");
        if (v instanceof Number n) {
            if (!Double.isFinite(n.doubleValue())) {
                throw new IllegalArgumentException(path + " 必须为有限数");
            }
            return v;
        }
        if (v instanceof String || v instanceof Boolean) return v;
        if (v instanceof JsonObject jo) return checkValue(jo.toMap(), path);
        if (v instanceof Map<?, ?> m) {
            var out = new TreeMap<String, Object>();
            for (var e : m.entrySet()) {
                if (!(e.getKey() instanceof String k) || k.isBlank()) {
                    throw new IllegalArgumentException(path + " 的 key 必须为非空字符串");
                }
                out.put(k, checkValue(e.getValue(), path + "." + k));
            }
            return Collections.unmodifiableMap(new LinkedHashMap<>(out));
        }
        if (v instanceof Iterable<?> it) {
            List<Object> list = new ArrayList<>();
            int i = 0;
            for (Object o : it) list.add(checkValue(o, path + "[" + (i++) + "]"));
            return Collections.unmodifiableList(list);
        }
        throw new IllegalArgumentException(path + " 仅支持 JSON 标量/对象/数组: "
            + v.getClass().getSimpleName());
    }
}
