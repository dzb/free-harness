package com.jujin.agent.data;

import com.jujin.freeway.http.HttpContext;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.Charset;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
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
        .connectTimeout(Duration.ofSeconds(5))
        .version(HttpClient.Version.HTTP_1_1).build();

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
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }

    /** Read a query parameter as a nullable string. */
    public static String queryParam(HttpContext ctx, String name) {
        return ctx.queryParam(name).orElse(null);
    }

    /** Read a query parameter with a default value. */
    public static String queryParam(HttpContext ctx, String name, String def) {
        return ctx.queryParam(name).filter(v -> !v.isBlank()).orElse(def);
    }

    /** Read a path variable as a nullable string. */
    public static String pathVar(HttpContext ctx, String name) {
        return ctx.pathVar(name).orElse(null);
    }

    // ── Shared formatting ─────────────────────────────

    /** Format last N K-line bars as a text block for LLM prompt context. */
    public static String formatKlineBars(List<? extends KLineBar> bars,
                                          String label, String source, int limit) {
        var sb = new StringBuilder(label + " (最近" + Math.min(bars.size(), limit) + "条, 来源: " + source + "):\n");
        int show = Math.min(bars.size(), limit);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++)
            sb.append(bars.get(i).toOhlcvString()).append("\n");
        return sb.toString();
    }

    /** Escape a JSON string value — for manual JSONL construction. */
    public static String escapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    /**
     * Robustly coerce a JDBC/mapped value into an {@link Instant}.
     * Handles the raw types different stores return for TIMESTAMP columns
     * ({@link Timestamp}, {@link LocalDateTime}, {@link OffsetDateTime},
     * {@link Instant}) plus ISO-8601 / JDBC-style strings. Empty on unknown.
     */
    public static Optional<Instant> toInstant(Object raw) {
        if (raw == null) return Optional.empty();
        if (raw instanceof Timestamp ts) return Optional.of(ts.toInstant());
        if (raw instanceof Instant i) return Optional.of(i);
        if (raw instanceof OffsetDateTime odt) return Optional.of(odt.toInstant());
        if (raw instanceof LocalDateTime ldt) return Optional.of(ldt.atZone(ZoneId.systemDefault()).toInstant());
        if (raw instanceof java.time.LocalDate ld) return Optional.of(ld.atStartOfDay(ZoneId.systemDefault()).toInstant());
        try {
            String s = String.valueOf(raw).strip();
            if (s.isEmpty()) return Optional.empty();
            if (s.indexOf(' ') == 10 && s.length() >= 19) {
                s = s.substring(0, 10) + "T" + s.substring(11);
            }
            try {
                return Optional.of(Instant.parse(s));
            } catch (Exception ignored) {
                return Optional.of(LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant());
            }
        } catch (Exception e) {
            return Optional.empty();
        }
    }

}
