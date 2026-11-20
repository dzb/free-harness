package com.jujin.harness.market.health;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 工具返回的「数据来源三件套」：{@code source / asOf / degraded(+reason)}。
 *
 * <p>纯函数（可测）：判定只看入参，不读全局状态，便于单测覆盖四种降级原因：
 * <ol>
 *   <li>服务源不是首选源（tencent 挂了走 sina/local-db …）</li>
 *   <li>数据 asOf 落后于预期（行情非最近交易日、新闻超过 N 天）</li>
 *   <li>走了本地库/缓存兜底</li>
 *   <li>该源当前处于限流冷却</li>
 * </ol>
 */
public final class SourceMeta {

    /** 新闻类新鲜度上限（天）：超过即视为降级。 */
    public static final int NEWS_FRESH_DAYS = 7;
    /** 资金流新鲜度上限（天）：源端通常滞后 1 天，超过 2 天才算落后。 */
    public static final int FUND_FLOW_FRESH_DAYS = 2;

    private SourceMeta() {}

    /** 三件套。 */
    public record Meta(String source, String asOf, boolean degraded, List<String> reasons) {
        /** 拼到工具返回尾部的一行（模型可读）。 */
        public String line() {
            if (!degraded) return "source=" + source + " asOf=" + asOf;
            return "source=" + source + " asOf=" + asOf + " degraded=true（"
                + String.join("；", reasons) + "）";
        }
    }

    /**
     * 判定。
     *
     * @param serving      实际服务的数据源（tencent/sina/local-db/…）
     * @param preferred    首选源（通常是 tencent）；null = 不比较
     * @param asOf         数据自身新鲜度（行情=最新交易日；新闻=最新条目日期），null = 未知
     * @param now          当前日期（CN）
     * @param cooldownMs   该源限流冷却剩余
     */
    public static Meta of(String serving, String preferred, LocalDate asOf, LocalDate now,
                          long cooldownMs) {
        var reasons = new ArrayList<String>();
        if (serving == null) serving = "unknown";
        if (preferred != null && !preferred.equals(serving)) {
            reasons.add("服务源不是首选（首选是 " + preferred + "）");   // 措辞避开「不可用」：会被执行账本判 FAILED
        }
        if ("local-db".equals(serving)) {
            reasons.add("走本地库兜底");
        }
        if (asOf != null && now != null && asOf.isBefore(now)) {
            long lag = ChronoUnit.DAYS.between(asOf, now);
            if (lag > 0) reasons.add("数据落后 " + lag + " 天（asOf " + asOf + "）");
        }
        if (cooldownMs > 0) {
            reasons.add("源限流冷却中（剩余 " + (cooldownMs / 1000) + "s）");
        }
        return new Meta(serving, asOf != null ? asOf.toString() : null,
            !reasons.isEmpty(), List.copyOf(reasons));
    }

    /** 新闻专用：asOf 落后超过 {@value #NEWS_FRESH_DAYS} 天才算降级。 */
    public static Meta ofNews(String serving, LocalDate asOf, LocalDate now, long cooldownMs) {
        var reasons = new ArrayList<String>();
        if (serving == null) serving = "unknown";
        if ("local-db".equals(serving)) reasons.add("走本地缓存");
        if (asOf != null && now != null) {
            long lag = ChronoUnit.DAYS.between(asOf, now);
            if (lag > NEWS_FRESH_DAYS) reasons.add("新闻落后 " + lag + " 天");
        }
        if (cooldownMs > 0) reasons.add("源限流冷却中（剩余 " + (cooldownMs / 1000) + "s）");
        return new Meta(serving, asOf != null ? asOf.toString() : null,
            !reasons.isEmpty(), List.copyOf(reasons));
    }

    /** 资金流专用：滞后超过 {@value #FUND_FLOW_FRESH_DAYS} 天才算降级。 */
    public static Meta ofFundFlow(String serving, LocalDate asOf, LocalDate now, long cooldownMs) {
        var reasons = new ArrayList<String>();
        if (serving == null) serving = "unknown";
        if (!"eastmoney".equals(serving)) {
            reasons.add("服务源不是首选（首选是 eastmoney）");
        }
        if (asOf != null && now != null) {
            long lag = ChronoUnit.DAYS.between(asOf, now);
            if (lag > FUND_FLOW_FRESH_DAYS) reasons.add("资金流落后 " + lag + " 天");
        }
        if (cooldownMs > 0) reasons.add("源限流冷却中（剩余 " + (cooldownMs / 1000) + "s）");
        return new Meta(serving, asOf != null ? asOf.toString() : null,
            !reasons.isEmpty(), List.copyOf(reasons));
    }

    /** Instant/字符串时间戳 → 日期（本地时区按 CN）。 */
    public static LocalDate dateOf(java.time.Instant instant) {
        return instant == null ? null
            : instant.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
    }

    /** 从时间戳里取日期（ISO 或 "yyyy-MM-dd HH:mm:ss"），失败返回 null。 */
    public static LocalDate dateOf(String stamp) {
        if (stamp == null || stamp.isBlank()) return null;
        String s = stamp.strip();
        try {
            return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
        } catch (Exception e) {
            try {
                return LocalDateTime.parse(s.replace(' ', 'T')).toLocalDate();
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
