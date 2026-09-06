package com.jujin.harness.data;

/**
 * 交易所枚举 — 股票挂牌交易的证券交易所。
 *
 * <p>对 A 股可通过代码前缀确定推导；对美股代码无法区分 NYSE/NASDAQ，
 * 默认返回 {@link #NASDAQ}，后续可通过 listing data 覆盖。
 */
public enum Exchange {

    /** 上海证券交易所 */
    SSE("上交所"),
    /** 深圳证券交易所 */
    SZSE("深交所"),
    /** 北京证券交易所 */
    BSE("北交所"),
    /** 纽约证券交易所 */
    NYSE("纽交所"),
    /** 纳斯达克 */
    NASDAQ("纳斯达克"),
    /** 香港交易所 */
    HKEX("港交所"),
    /** 无法判断 */
    UNKNOWN("未知");

    private final String label;

    Exchange(String label) { this.label = label; }

    /** 中文显示名。 */
    public String label() { return label; }

    /**
     * 从股票代码前缀推导交易所。
     *
     * <p>市场分类委托 {@link Market#detect(String)}，交易所按代码前缀细分。
     */
    public static Exchange detect(String code) {
        if (code == null || code.isBlank()) return UNKNOWN;
        return switch (Market.detect(code)) {
            case CN -> detectCn(code);
            case HK -> HKEX;
            case US -> NASDAQ; // NYSE cannot be distinguished from ticker alone
        };
    }

    private static Exchange detectCn(String code) {
        // 北交所 920 代码段（2024-10 启用，新上市+存量迁移）— 需在 9 前缀判断之前
        if (code.startsWith("920")) return BSE;
        char first = code.charAt(0);
        if (first == '6' || first == '9') return SSE; // 9 = 900 B 股（上交所）
        if (first == '8' || first == '4') return BSE;
        return SZSE; // 0, 2, 3
    }
}
