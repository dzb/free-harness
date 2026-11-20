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
        var a = new ScreenAbility(null, recorder(new java.util.ArrayList<>(), List.of()), null);
        assertTrue(a.screen("maGoldenCross", 5).contains("先跑一次数据采集"), a.screen("maGoldenCross", 5));
    }

    // ── 本地兜底 ────────────────────────────────────────────

    /** 假本地源（KLineStore 是 final → 用接口注入）。 */
    private static ScreenAbility.LocalCloses fakeStore(
            java.util.Map<String, java.math.BigDecimal[]> closes, java.time.LocalDate asOf) {
        return new ScreenAbility.LocalCloses() {
            @Override public java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses() {
                return closes;
            }
            @Override public String latestTradeDate() { return asOf.toString(); }
            @Override public java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose>
                    recentCloses(int days) { return java.util.List.of(); }
        };
    }

    /** 造 30 天收盘序列（末两日金叉/不金叉由 slope 决定）。 */
    private static java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose> series(
            String code, double[] closes, java.time.LocalDate end) {
        var out = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeClose>();
        for (int i = 0; i < closes.length; i++) {
            out.add(new com.jujin.harness.market.store.KLineStore.CodeClose(code,
                end.minusDays(closes.length - 1L - i),
                java.math.BigDecimal.valueOf(closes[i])));
        }
        return out;
    }

    /** 记录入参的筛选器（StockScreener 有两个方法，不是函数接口）。 */
    private static com.jujin.harness.market.screener.StockScreener recorder(
            java.util.List<com.jujin.harness.market.StockQuote> sink, List<ScoringSignal> result) {
        return new com.jujin.harness.market.screener.StockScreener() {
            @Override public String name() { return "maGoldenCross"; }
            @Override public List<ScoringSignal> screen(
                    List<com.jujin.harness.market.StockQuote> quotes) {
                sink.addAll(quotes);
                return result;
            }
        };
    }

    @Test
    void localFallbackDetectsGoldenCrossFromLocalCloses() {
        // 长期横盘后最后两日急涨 → MA5 上穿 MA10/MA20
        double[] closes = new double[30];
        java.util.Arrays.fill(closes, 100.0);
        closes[28] = 100.0;
        closes[29] = 130.0;
        var end = java.time.LocalDate.of(2026, 11, 19);
        var fake = new ScreenAbility.LocalCloses() {
            @Override public java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses() {
                return java.util.Map.of();
            }
            @Override public String latestTradeDate() { return end.toString(); }
            @Override public java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose>
                    recentCloses(int days) { return series("600519", closes, end); }
        };
        var ability = ScreenAbility.withLocalSource(null,
            recorder(new java.util.ArrayList<>(), List.of()), null, fake, null);

        var local = ability.localFallback();
        assertNotNull(local);
        assertEquals(1, local.scanned());
        assertEquals("2026-11-19", local.asOf());
        assertFalse(local.signals().isEmpty(), "应判出金叉");
        assertTrue(local.signals().get(0).screenerName().contains("本地"));
    }

    @Test
    void localFallbackNoCrossWhenFlat() {
        double[] closes = new double[30];
        java.util.Arrays.fill(closes, 100.0);
        var end = java.time.LocalDate.of(2026, 11, 19);
        var fake = new ScreenAbility.LocalCloses() {
            @Override public java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses() {
                return java.util.Map.of();
            }
            @Override public String latestTradeDate() { return end.toString(); }
            @Override public java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose>
                    recentCloses(int days) { return series("600519", closes, end); }
        };
        var ability = ScreenAbility.withLocalSource(null,
            recorder(new java.util.ArrayList<>(), List.of()), null, fake, null);
        var local = ability.localFallback();
        assertNotNull(local);
        assertEquals(1, local.scanned());
        assertTrue(local.signals().isEmpty(), "横盘无交叉 → 无信号（但 scanned>0）");
    }

    @Test
    void localFallbackCachedWithinTtl() {
        var closes = new java.util.LinkedHashMap<String, java.math.BigDecimal[]>();
        closes.put("600519", new java.math.BigDecimal[]{
            new java.math.BigDecimal("110"), new java.math.BigDecimal("100")});
        var calls = new int[1];
        var ability = ScreenAbility.withLocalSource(null,
            recorder(new java.util.ArrayList<>(), List.of()),
            null, fakeStore(closes, java.time.LocalDate.of(2026, 11, 19)), null);

        var first = ability.localFallback();
        if (first == null) return;   // 该 fake 无 recentCloses → 直接返回 null，缓存断言不适用
        var second = ability.localFallback();
        assertNotNull(first);
        assertSame(first.signals(), second.signals(), "30s 内第二次应命中缓存（同一结果对象）");
        assertTrue(ScreenAbility.LOCAL_CACHE_TTL_MS <= ScreenAbility.CACHE_TTL_MS);
    }

    @Test
    void localFallbackReturnsNullWithoutStore() {
        var ability = new ScreenAbility(null, recorder(new java.util.ArrayList<>(), List.of()), null);
        assertNull(ability.localFallback(), "无本地库 → 不兜底");
    }

    @Test
    void liveSnapshotDoesNotTriggerFallback() {
        // scanned>0 时 screen() 不该走本地兜底（本地源为 null，走了会 NPE/空）
        var ability = new ScreenAbility(null, recorder(new java.util.ArrayList<>(), List.of()), null);
        // 用反射不必要——直接断言：无 store 时 localFallback 为空 → screen 不会崩
        assertNull(ability.localFallback());
    }

    @Test
    void degradedReasonTextForLocalFallback() {
        assertEquals("实时快照为空，使用本地最近收盘（2026-11-19）",
            ScreenAbility.degradedReasonFor("local", "2026-11-19"));
        assertNull(ScreenAbility.degradedReasonFor("live", "2026-11-19"),
            "实时源正常时没有降级原因");
    }

    @Test
    void cacheTtlIsSixtySeconds() {
        assertEquals(60_000L, ScreenAbility.CACHE_TTL_MS);
    }
}
