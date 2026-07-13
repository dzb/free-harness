package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.KlineStore;

import java.time.LocalDate;

/**
 * 选股宇宙过滤器 — 剔除 ST/*ST/退市/次新/停牌, 回测与实盘共用。
 */
public final class UniverseFilter {

    private static final int MIN_TRADING_DAYS = 60;
    private static final String[] ST_PREFIXES = {"ST", "*ST", "SST", "S*ST", "NST"};

    private UniverseFilter() {}

    /** 快速判断: 股票名称是否 ST/*ST/退市（纯名称, 无 KlineStore 开销）。 */
    public static boolean isStStock(String name) {
        if (name == null || name.isBlank()) return true;
        String u = name.toUpperCase().strip();
        return u.startsWith("*ST") || u.startsWith("ST")
            || u.startsWith("SST") || u.startsWith("S*ST")
            || u.startsWith("NST") || u.contains("退");
    }

    /** 股票是否可交易: 非ST、上市≥60天、未长期停牌。 */
    public static boolean isTradeable(String code, String name, LocalDate asOf,
                                       StockInfoIndex index, KlineStore store) {
        if (name == null || name.isBlank()) return false;
        String upper = name.toUpperCase();
        for (String p : ST_PREFIXES) {
            if (upper.startsWith(p)) return false;
        }
        // 上市天数检查
        int tradingDays = countTradingDays(code, asOf, store);
        return tradingDays >= MIN_TRADING_DAYS;
    }

    private static int countTradingDays(String code, LocalDate asOf, KlineStore store) {
        try {
            var bars = store.query(code, Market.CN, KlineStore.Period.DAILY,
                asOf.minusDays(365), asOf);
            if (bars == null) return 0;
            int count = 0;
            for (var b : bars) {
                if (!b.date().isAfter(asOf)) count++;
            }
            return count;
        } catch (Exception e) {
            return 0;
        }
    }
}
