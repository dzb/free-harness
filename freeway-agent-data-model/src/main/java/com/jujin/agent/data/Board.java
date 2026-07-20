package com.jujin.agent.data;

/**
 * 板块枚举 — 股票所属的交易板块。
 *
 * <p>板块决定了交易规则（涨跌幅限制、T+1/T+0、开户门槛等），
 * 对技术分析和风险评估有直接影响。
 */
public enum Board {

    /** 主板（沪深主板） */
    MAIN("主板"),
    /** 创业板（深交所，300xxx） */
    GEM("创业板"),
    /** 科创板（上交所，688xxx） */
    STAR("科创板"),
    /** 北交所（8xxxxx / 4xxxxx） */
    BSE_BOARD("北交所"),
    /** 港股主板 */
    HK_MAIN("港股主板"),
    /** 美股主板 */
    US_MAIN("美股主板"),
    /** 无法判断 */
    UNKNOWN("未知");

    private final String label;

    Board(String label) { this.label = label; }

    /** 中文显示名。 */
    public String label() { return label; }

    /**
     * 从股票代码前缀推导板块。
     *
     * <p>市场分类委托 {@link Market#detect(String)}，板块按代码前缀细分。
     */
    public static Board detect(String code) {
        if (code == null || code.isBlank()) return UNKNOWN;
        return switch (Market.detect(code)) {
            case CN -> detectCn(code);
            case HK -> HK_MAIN;
            case US -> US_MAIN;
        };
    }

    private static Board detectCn(String code) {
        if (code.startsWith("688") || code.startsWith("689")) return STAR;
        if (code.startsWith("300") || code.startsWith("301")) return GEM;
        if (code.startsWith("8") || code.startsWith("4")) return BSE_BOARD;
        return MAIN; // 600, 601, 603, 000, 001, 002, 003
    }
}
