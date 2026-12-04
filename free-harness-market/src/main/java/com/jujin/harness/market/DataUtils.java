package com.jujin.harness.market;

import com.jujin.freeway.http.HttpExchange;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.nio.charset.Charset;
import java.sql.Timestamp;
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

    /** BigDecimal from Double，null → ZERO（因子/事件同步共用）。 */
    public static BigDecimal bdOrZero(Double v) {
        return v != null ? BigDecimal.valueOf(v) : BigDecimal.ZERO;
    }

    /**
     * 宽松日期解析：截前 10 字符后 {@code LocalDate.parse}，失败 null。
     * （东财 f 系列 / 财务表的 {@code yyyy-MM-dd HH:mm:ss} 与纯日期两种形状）
     */
    public static LocalDate parseDateLenient(String value) {
        if (value == null || value.length() < 10) return null;
        try { return LocalDate.parse(value.substring(0, 10)); }
        catch (RuntimeException e) { return null; }
    }

    /** Parse long from field[i], 0 on empty. */
    public static long lng(String[] f, int i) {
        String v = field(f, i);
        return v.isEmpty() ? 0L : Long.parseLong(v);
    }

    /** Parse int query parameter with default. */
    public static int intParam(HttpExchange ctx, String name, int def) {
        String v = queryParam(ctx, name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }

    /** Read a query parameter as a nullable string. */
    public static String queryParam(HttpExchange ctx, String name) {
        return ctx.queryParam(name).orElse(null);
    }

    /** Read a query parameter with a default value. */
    public static String queryParam(HttpExchange ctx, String name, String def) {
        return ctx.queryParam(name).filter(v -> !v.isBlank()).orElse(def);
    }

    /**
     * 安全 ID（文件名组件）— userId / session / 代码等会以字符串直接参与文件路径拼接，
     * 必须限定字符集，杜绝 {@code ../} 越界写（个人本机工具同样必要：误传一次就会
     * 静默覆写/污染存储目录，重启后表现为"数据丢了"）。
     */
    public static boolean isSafeId(String s) {
        // "." / ".." 的字符集虽合法，但作为目录组件会逃出预期根目录，必须显式拒绝。
        return s != null && !".".equals(s) && !"..".equals(s)
            && s.matches("[A-Za-z0-9._\\-]{1,64}");
    }

    /**
     * Throwable → 永不 null 的错误描述。
     *
     * <p>{@code Map.of} 拒绝 null value — handler 里 {@code Map.of("error", e.getMessage())}
     * 遇 NPE（message 为 null）会抛二次异常，把一次可诊断的失败升级成整请求 500 崩溃
     * （审计 2026-09：约 22 处同型）。NPE 恰恰是流式假 HOLD 等故障的常见产物，必须兜住。
     */
    public static String errorMessage(Throwable t) {
        String m = t.getMessage();
        return (m != null && !m.isBlank()) ? m : t.getClass().getSimpleName();
    }

    /**
     * Read a path variable. Routes guarantee presence — absence means a
     * route/handler mismatch (programmer error), surfaced as 400 via the
     * {@code IllegalArgumentException} mapper, never a downstream NPE→500.
     */
    public static String pathVar(HttpExchange ctx, String name) {
        return ctx.pathVar(name)
            .orElseThrow(() -> new IllegalArgumentException("missing path variable: " + name));
    }

    // ── Shared formatting ─────────────────────────────

    /** Format last N K-line bars as a text block for LLM prompt context. */
    public static String formatKLineBars(List<? extends KLineBar> bars,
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


    /** 工具参数里的 6 位代码提取+归一（quotes/data-router 两 ability 共用，轮次 2 去重）。
     *  非法/缺失返回 null。 */
    public static String codeArg(com.jujin.freeway.commons.json.JsonObject args) {
        if (args == null) return null;
        String c = args.getString("code");
        if (c == null) return null;
        String norm = com.jujin.harness.market.TickerNormalizer.normalize(c.trim(), com.jujin.harness.market.Market.CN);
        return norm.isEmpty() ? null : norm;
    }

    /** 新浪"股→手"量纲换算单源（库内 volume 以手为单位）。科创板 688 新浪与库内同为
     *  股级，不换算（误 /100 会被 AnchorValidator 100 倍校验拒绝）。
     *  轮次 2 去重：此前 SinaKLineClient/SinaQuoteClient 各写一份 startsWith("688") 判断。 */
    public static long lotsFromShares(String code, long shares) {
        return code.startsWith("688") ? shares : Math.round(shares / 100.0);
    }
}
