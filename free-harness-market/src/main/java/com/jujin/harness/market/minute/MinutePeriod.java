package com.jujin.harness.market.minute;

import java.util.Locale;

/**
 * 分钟线周期 — 与腾讯 {@code mkline} 的周期键一一对应。
 *
 * <p>单次最多 640 根（腾讯服务端上限）：
 * <ul>
 *   <li>{@link #M1} ≈ 2.7 个交易日</li>
 *   <li>{@link #M5} ≈ 13 个交易日</li>
 *   <li>{@link #M15} ≈ 40 个交易日</li>
 *   <li>{@link #M30} ≈ 80 个交易日</li>
 *   <li>{@link #M60} ≈ 160 个交易日</li>
 * </ul>
 *
 * <p>分时数据只用于**事后校验**（日线代理的误报率）与诊断佐证；
 * 回测/评分仍以日线为准，不因分钟数据缺失而改变结论。
 */
public enum MinutePeriod {

    M1("m1", 1),
    M5("m5", 5),
    M15("m15", 15),
    M30("m30", 30),
    M60("m60", 60);

    private final String key;
    private final int minutes;

    MinutePeriod(String key, int minutes) {
        this.key = key;
        this.minutes = minutes;
    }

    /** 腾讯接口周期键（{@code m5} 等）。 */
    public String key() { return key; }

    /** 周期分钟数。 */
    public int minutes() { return minutes; }

    /**
     * 解析用户输入 — 接受 {@code 5m}、{@code m5}、{@code 5}、{@code 5m} 大小写不敏感。
     *
     * @return 无法识别返回 {@code null}（调用方给 400 或回落默认值）
     */
    public static MinutePeriod parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("m")) s = s.substring(1);
        if (s.endsWith("m")) s = s.substring(0, s.length() - 1);
        return switch (s) {
            case "1" -> M1;
            case "5" -> M5;
            case "15" -> M15;
            case "30" -> M30;
            case "60" -> M60;
            default -> null;
        };
    }

    /** 缺省周期（5 分钟：覆盖两周、足够看到单日形态）。 */
    public static MinutePeriod defaultPeriod() { return M5; }
}
