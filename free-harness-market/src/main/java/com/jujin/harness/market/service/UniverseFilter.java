package com.jujin.harness.market.service;

import com.jujin.harness.market.store.KlineStore;
import com.jujin.harness.market.Board;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.List;

/**
 * 选股宇宙过滤器 — 剔除 ST/*ST/退市/次新/停牌, 回测与实盘共用。
 */
public final class UniverseFilter {

    private static final int MIN_TRADING_DAYS = 60;
    private static final String[] ST_PREFIXES = {"ST", "*ST", "SST", "S*ST", "NST"};

    private UniverseFilter() {}

    public static boolean isStStock(String name) {
        if (name == null || name.isBlank()) return true;
        String u = name.toUpperCase().strip();
        return u.startsWith("*ST") || u.startsWith("ST")
            || u.startsWith("SST") || u.startsWith("S*ST")
            || u.startsWith("NST") || u.contains("退");
    }

    /** 北交所代码独立于沪深股票交易规则，VALUE 不纳入同一排名宇宙。 */
    public static boolean isBseCode(String code) {
        return Board.detect(code) == Board.BSE_BOARD;
    }

    public static boolean isTradeable(String code, String name, LocalDate asOf,
                                       StockInfoIndex index, KlineStore store) {
        if (name == null || name.isBlank()) return false;
        String upper = name.toUpperCase();
        for (String p : ST_PREFIXES) {
            if (upper.startsWith(p)) return false;
        }
        int tradingDays = countTradingDays(code, asOf, store);
        return tradingDays >= MIN_TRADING_DAYS;
    }

    public static boolean isLiquid(String code, LocalDate asOf, List<KLineBar> preloadedBars) {
        if (preloadedBars == null || preloadedBars.size() < 20) return false;
        double sum = 0; int n = 0;
        for (int i = Math.max(0, preloadedBars.size() - 20); i < preloadedBars.size(); i++) {
            var b = preloadedBars.get(i);
            if (b.date().isAfter(asOf)) break;
            double amount = b.amount() != null && b.amount().doubleValue() > 0
                ? b.amount().doubleValue()
                : b.close().doubleValue() * b.volume();
            if (amount > 0) { sum += amount; n++; }
        }
        return n >= 10 && sum / n > 10_000_000;
    }

    public static boolean isLiquid(String code, LocalDate asOf, KlineStore store) {
        try {
            var bars = store.query(code, Market.CN, KlineStore.Period.DAILY,
                asOf.minusDays(40), asOf);
            if (bars == null || bars.size() < 20) return false;
            double sum = 0; int n = 0;
            for (int i = Math.max(0, bars.size()-20); i < bars.size(); i++) {
                var b = bars.get(i);
                if (b.date().isAfter(asOf)) break;
                double amount = b.amount() != null && b.amount().doubleValue() > 0
                    ? b.amount().doubleValue()
                    : b.close().doubleValue() * b.volume();
                if (amount > 0) { sum += amount; n++; }
            }
            return n >= 10 && sum / n > 10_000_000;
        } catch (Exception e) { return false; }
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
