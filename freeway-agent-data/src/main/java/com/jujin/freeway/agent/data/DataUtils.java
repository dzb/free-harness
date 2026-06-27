package com.jujin.freeway.agent.data;

import com.jujin.freeway.http.HttpContext;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.Charset;
import java.time.Duration;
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

    /** Shared HttpClient — reuse across all clients for connection pooling. */
    public static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();

    // ── Intraday cache (TTL: same calendar day) ─────

    private static final java.util.Map<String, Object> CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> CACHE_TIME = new java.util.concurrent.ConcurrentHashMap<>();

    /** Get cached value if still fresh today. */
    @SuppressWarnings("unchecked")
    public static <T> T cacheGet(String key) {
        Long ts = CACHE_TIME.get(key);
        if (ts == null) return null;
        if (System.currentTimeMillis() - ts > java.time.Duration.ofHours(1).toMillis()) {
            CACHE.remove(key); CACHE_TIME.remove(key);
            return null;
        }
        return (T) CACHE.get(key);
    }

    /** Store value in cache with current timestamp. */
    public static void cachePut(String key, Object value) {
        CACHE.put(key, value);
        CACHE_TIME.put(key, System.currentTimeMillis());
    }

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

}
