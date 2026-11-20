package com.jujin.harness.market.ability;

import com.jujin.harness.market.screener.ScoringSignal;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** screen_stocks：截断上限 + 返回形状 + limit 钳制。 */
class ScreenAbilityTest {

    private static ScoringSignal sig(String code, int score) {
        return new ScoringSignal(code, "maGoldenCross", BigDecimal.valueOf(score),
            "MA5 上穿 MA20", LocalDate.of(2026, 11, 20));
    }

    @Test
    void compactTruncatesToLimit() {
        var signals = List.of(sig("600519", 90), sig("000333", 80), sig("601318", 70));
        var m = ScreenAbility.compact("maGoldenCross", 5579, signals, true, 2);
        assertEquals(5579, m.get("scanned"));
        assertEquals(3, m.get("matched"), "matched 是真实命中数（不截断）");
        assertEquals(true, m.get("cached"));
        @SuppressWarnings("unchecked")
        var stocks = (List<?>) m.get("stocks");
        assertEquals(2, stocks.size(), "返回只给 limit 条");
    }

    @Test
    void limitHasHardCap() {
        assertEquals(20, ScreenAbility.MAX_LIMIT);
        assertEquals(10, ScreenAbility.DEFAULT_LIMIT);
        var signals = java.util.stream.IntStream.range(0, 30)
            .mapToObj(i -> sig(String.format("6005%02d", i), 100 - i)).toList();
        var m = ScreenAbility.compact("maGoldenCross", 5579, signals, false, 99);
        @SuppressWarnings("unchecked")
        var stocks = (List<?>) m.get("stocks");
        assertEquals(20, stocks.size(), "上限 20，即使请求 99");
    }

    @Test
    void emptyUniverseExplainsWhatToDo() {
        // accounts=null → universe 空 → 明确报"先采集"，而不是 NPE/空结果
        var a = new ScreenAbility(null, new com.jujin.harness.market.screener.StockScreener() {
            @Override public String name() { return "maGoldenCross"; }
            @Override public List<ScoringSignal> screen(
                    List<com.jujin.harness.market.StockQuote> quotes) { return List.of(); }
        }, null);
        assertTrue(a.screen("maGoldenCross", 5).contains("先跑一次数据采集"), a.screen("maGoldenCross", 5));
    }

    @Test
    void cacheTtlIsSixtySeconds() {
        assertEquals(60_000L, ScreenAbility.CACHE_TTL_MS);
    }
}
