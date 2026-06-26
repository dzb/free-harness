package com.jujin.freeway.agent.data;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;

import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.util.regex.Pattern;

/** Shared constants and helpers used across data-layer clients and modules. */
public final class DataUtils {

    private DataUtils() {}

    // ── Shared constants ────────────────────────────

    /** GBK charset for Chinese financial APIs (Tencent, Sina). */
    public static final Charset GBK = Charset.forName("GBK");

    /** User-Agent header for HTTP requests. */
    public static final String UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36";

    /** Regex to extract the first quoted string from API responses. */
    public static final Pattern QUOTED = Pattern.compile("\"(.+)\"");

    // ── Field accessors ─────────────────────────────

    /** Returns field[i] trimmed, or empty string. */
    public static String field(String[] f, int i) {
        return i < f.length ? f[i].strip() : "";
    }

    /** Parse BigDecimal from field[i], null on empty. */
    public static BigDecimal bd(String[] f, int i) {
        String v = field(f, i);
        return v.isEmpty() ? null : new BigDecimal(v);
    }

    /** Parse BigDecimal from string, null on empty. */
    public static BigDecimal bd(String s) {
        if (s == null || s.isBlank()) return null;
        try { return new BigDecimal(s); } catch (NumberFormatException e) { return null; }
    }

    /** Parse long from field[i], 0 on empty. */
    public static long lng(String[] f, int i) {
        String v = field(f, i);
        return v.isEmpty() ? 0L : Long.parseLong(v);
    }

    /** Parse int query parameter with default. */
    public static int intParam(HttpContext ctx, String name, int def) {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }

    // ── JsonObject factories (like Map.of, but returns JsonObject) ─

    /** Factory: JsonObject with 1 key-value pair. */
    public static JsonObject json(String k1, Object v1) {
        return JsonUtils.object().put(k1, v1);
    }
    /** Factory: JsonObject with 2 key-value pairs. */
    public static JsonObject json(String k1, Object v1, String k2, Object v2) {
        return JsonUtils.object().put(k1, v1).put(k2, v2);
    }
    /** Factory: JsonObject with 3 key-value pairs. */
    public static JsonObject json(String k1, Object v1, String k2, Object v2,
                                   String k3, Object v3) {
        return JsonUtils.object().put(k1, v1).put(k2, v2).put(k3, v3);
    }
    /** Factory: JsonObject with 4 key-value pairs. */
    public static JsonObject json(String k1, Object v1, String k2, Object v2,
                                   String k3, Object v3, String k4, Object v4) {
        return JsonUtils.object().put(k1, v1).put(k2, v2).put(k3, v3).put(k4, v4);
    }
    /** Factory: JsonObject with 5 key-value pairs. */
    public static JsonObject json(String k1, Object v1, String k2, Object v2,
                                   String k3, Object v3, String k4, Object v4,
                                   String k5, Object v5) {
        return JsonUtils.object().put(k1, v1).put(k2, v2).put(k3, v3).put(k4, v4).put(k5, v5);
    }
    /** Factory: JsonObject with 6 key-value pairs. */
    public static JsonObject json(String k1, Object v1, String k2, Object v2,
                                   String k3, Object v3, String k4, Object v4,
                                   String k5, Object v5, String k6, Object v6) {
        return JsonUtils.object().put(k1, v1).put(k2, v2).put(k3, v3)
            .put(k4, v4).put(k5, v5).put(k6, v6);
    }
}
