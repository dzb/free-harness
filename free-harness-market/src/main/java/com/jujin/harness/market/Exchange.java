package com.jujin.harness.market;

/**
 * 交易所枚举 — 股票挂牌交易的证券交易所。
 *
 * <p>只需通过 A 股代码前缀推导（沪/深/北三个交易所）。
 */
public enum Exchange {

    /** 上海证券交易所 */
    SSE("上交所"),
    /** 深圳证券交易所 */
    SZSE("深交所"),
    /** 北京证券交易所 */
    BSE("北交所"),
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
        // 非 A 股代码（港股/美股形态）不再猜测交易所：归一化失败即 UNKNOWN
        String cn = TickerNormalizer.normalize(code);
        if (cn.isEmpty()) return UNKNOWN;
        return detectCn(cn);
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
