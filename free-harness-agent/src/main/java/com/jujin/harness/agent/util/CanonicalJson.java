package com.jujin.harness.agent.util;

import java.util.ArrayList;

/**
 * 稳定 JSON 序列化 —— 对象键字典序、数组保序、字符串转义。
 *
 * <p>用途：工具调用参数指纹（审批记忆 / 死循环守卫）。同一组参数无论来自
 * {@code LinkedHashMap} 的不同插入顺序，还是 {@code JsonObject}，都必须得到同一个字符串；
 * 否则「相同调用」会被误判为不同，循环守卫与「总是允许」都会失效。
 *
 * <p>不追求与任意 JSON 库字节一致；只保证**同一逻辑值 → 同一输出**。
 */
public final class CanonicalJson {

    private CanonicalJson() {
    }

    public static String of(Object value) {
        var sb = new StringBuilder();
        append(sb, value);
        return sb.toString();
    }

    private static void append(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            appendString(sb, s);
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof com.jujin.freeway.commons.json.JsonObject jo) {
            sb.append('{');
            var keys = new ArrayList<>(jo.keySet());
            keys.sort(String::compareTo);
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                appendString(sb, k);
                sb.append(':');
                append(sb, jo.get(k));
            }
            sb.append('}');
        } else if (value instanceof com.jujin.freeway.commons.json.JsonArray ja) {
            sb.append('[');
            for (int i = 0; i < ja.size(); i++) {
                if (i > 0) sb.append(',');
                append(sb, ja.get(i));
            }
            sb.append(']');
        } else if (value instanceof java.util.Map<?, ?> map) {
            sb.append('{');
            var keys = new ArrayList<String>();
            for (Object k : map.keySet()) keys.add(String.valueOf(k));
            keys.sort(String::compareTo);
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                appendString(sb, k);
                sb.append(':');
                append(sb, map.get(k));
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object item : it) {
                if (!first) sb.append(',');
                first = false;
                append(sb, item);
            }
            sb.append(']');
        } else if (value.getClass().isArray()) {
            sb.append('[');
            int n = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(',');
                append(sb, java.lang.reflect.Array.get(value, i));
            }
            sb.append(']');
        } else {
            // 其他结构化值：用其 JSON 表示再规范化一次；无法解析则按字符串处理
            String json = com.jujin.freeway.commons.json.JsonUtils.toJson(value);
            if (json != null && !json.isBlank()) {
                try {
                    var parsed = com.jujin.freeway.commons.json.JsonUtils.parse(json);
                    if (parsed != null) {
                        append(sb, parsed);
                        return;
                    }
                } catch (Exception ignored) {
                    // 不是合法 JSON —— 按字符串处理
                }
            }
            appendString(sb, String.valueOf(value));
        }
    }

    private static void appendString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}
