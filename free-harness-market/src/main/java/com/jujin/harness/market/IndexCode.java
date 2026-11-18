package com.jujin.harness.market;

import java.util.List;
import java.util.Map;

/**
 * 指数代码命名空间 — 指数与个股彻底隔离。
 *
 * <p>个股 K 线存 {@code kline_daily}（6 位裸码 + market=CN）；
 * 指数存独立表 {@code kline_index}，code 一律带交易所前缀（如 {@code SH000906}），
 * 命名上杜绝"000906 究竟是中证800还是股票"这类冲突。
 *
 * <p>旧配置里的裸码（如 ScoringProfile 的 "000906"）经 {@link #normalize} 显式映射到
 * 指数命名空间。
 */
public final class IndexCode {

    private IndexCode() {}

    /** 中证800 — 沪深300+中证500，大中市值基准（VALUE/QUANT 默认）。 */
    public static final String CSI800 = "SH000906";
    /** 中证500 — 中盘基准（GARP 默认）。 */
    public static final String CSI500 = "SH000905";
    /** 沪深300 — 大盘蓝筹。 */
    public static final String HS300  = "SH000300";
    /** 上证综指。 */
    public static final String SHCOMP = "SH000001";
    /** 深证成指。 */
    public static final String SZSE   = "SZ399001";

    /** 日常维护清单：回测可用的全部基准指数。 */
    public static final List<String> DEFAULT_SET = List.of(CSI800, CSI500, HS300, SHCOMP, SZSE);

    /** 默认回测基准（承接旧默认 000905 → 中证500）。 */
    public static final String DEFAULT_BENCHMARK = CSI500;

    /** 裸码 → 带前缀规范码 的映射（显式，避免按首字符猜测撞个股）。 */
    private static final Map<String, String> LEGACY = Map.of(
        "000906", CSI800,
        "000905", CSI500,
        "000300", HS300,
        "000001", SHCOMP,
        "399001", SZSE
    );

    /**
     * 规范化指数代码：裸码按映射表转带前缀形式；已是前缀形式（SH/SZ 开头）原样返回；
     * 未知裸码抛 {@link IllegalArgumentException}（宁可失败也不静默拿到个股数据）。
     */
    public static String normalize(String code) {
        if (code == null || code.isBlank()) return DEFAULT_BENCHMARK;
        String c = code.trim().toUpperCase();
        if (c.startsWith("SH") || c.startsWith("SZ")) return c;
        String mapped = LEGACY.get(c);
        if (mapped != null) return mapped;
        throw new IllegalArgumentException("未知指数代码: " + code
            + "（指数必须带前缀或映射: " + LEGACY.keySet() + "）");
    }

    /** 校验是否为合法指数代码（不抛异常）。 */
    public static boolean isValid(String code) {
        try {
            normalize(code);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}