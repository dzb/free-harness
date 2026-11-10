package com.jujin.harness.market;

import java.util.Locale;

/**
 * Target market for a stock code.
 *
 * <p>A 股专用：本项目只服务沪深京 A 股，港股/美股已整体移除（2026-10-31）。
 * 枚举保留单值形态，使 {@code switch} 与 {@code values()} 循环不必改造。
 */
public enum Market {
    /** A-share (Shanghai/Shenzhen/Beijing) */
    CN;

    /**
     * Detect market from a raw ticker string — always {@link #CN}.
     *
     * <p>保留该入口只为「代码规范化前的形态判断」这一调用面不散开；
     * 非 6 位数字代码会在 {@link TickerNormalizer} 里被判为无效，而不是落到别的市场。
     */
    /**
     * Parse a persisted/route-supplied market name, defaulting to {@link #CN}.
     *
     * <p>旧数据里可能残留 "US"/"HK"（多市场时期的诊断/记忆记录）——这里不抛异常，
     * 一律降级为 CN，避免一条历史记录把整个列表读崩。
     */
    public static Market parse(String raw) {
        if (raw == null || raw.isBlank()) return CN;
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return CN;
        }
    }

    public static Market detect(String raw) {
        if (raw == null) return CN;
        // 只为保持大小写归一化的既有行为（不得抛出），值恒为 CN
        raw.trim().toUpperCase(Locale.ROOT);
        return CN;
    }
}
