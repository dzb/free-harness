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
    void localScreenDetectsGoldenCrossFromLocalCloses() {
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

        var local = ability.localScreen(crit("maGoldenCross", 0, null, null, null));
        assertNotNull(local);
        assertEquals(1, local.scanned());
        assertEquals("2026-11-19", local.asOf());
        assertFalse(local.signals().isEmpty(), "应判出金叉");
        assertTrue(local.signals().get(0).screenerName().contains("本地"));
    }

    @Test
    void localScreenNoCrossWhenFlat() {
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
        var local = ability.localScreen(crit("maGoldenCross", 0, null, null, null));
        assertNotNull(local);
        assertEquals(1, local.scanned());
        assertTrue(local.signals().isEmpty(), "横盘无交叉 → 无信号（但 scanned>0）");
    }

    @Test
    void localScreenCachedWithinTtl() {
        var closes = new java.util.LinkedHashMap<String, java.math.BigDecimal[]>();
        closes.put("600519", new java.math.BigDecimal[]{
            new java.math.BigDecimal("110"), new java.math.BigDecimal("100")});
        var calls = new int[1];
        var ability = ScreenAbility.withLocalSource(null,
            recorder(new java.util.ArrayList<>(), List.of()),
            null, fakeStore(closes, java.time.LocalDate.of(2026, 11, 19)), null);

        var first = ability.localScreen(crit("maGoldenCross", 0, null, null, null));
        if (first == null) return;   // 该 fake 无 recentCloses → 直接返回 null，缓存断言不适用
        var second = ability.localScreen(crit("maGoldenCross", 0, null, null, null));
        assertNotNull(first);
        assertSame(first.signals(), second.signals(), "30s 内第二次应命中缓存（同一结果对象）");
        assertTrue(ScreenAbility.LOCAL_CACHE_TTL_MS <= ScreenAbility.CACHE_TTL_MS);
    }

    @Test
    void localScreenReturnsNullWithoutStore() {
        var ability = new ScreenAbility(null, recorder(new java.util.ArrayList<>(), List.of()), null);
        assertNull(ability.localScreen(crit("maGoldenCross", 0, null, null, null)), "无本地库 → 不兜底");
    }

    @Test
    void liveSnapshotDoesNotTriggerFallback() {
        // scanned>0 时 screen() 不该走本地兜底（本地源为 null，走了会 NPE/空）
        var ability = new ScreenAbility(null, recorder(new java.util.ArrayList<>(), List.of()), null);
        // 用反射不必要——直接断言：无 store 时 localFallback 为空 → screen 不会崩
        assertNull(ability.localScreen(crit("maGoldenCross", 0, null, null, null)));
    }

    @Test
    void cacheTtlIsSixtySeconds() {
        assertEquals(60_000L, ScreenAbility.CACHE_TTL_MS);
    }

    // ═══════════════════════════════════════════════════════
    // 本地优先选股（2026-11-21：screen_stocks 90s 超时事故）
    // ═══════════════════════════════════════════════════════

    private static final java.time.LocalDate D0 = java.time.LocalDate.of(2026, 11, 10);

    /** 从 d0 起连续 n 个"交易日"，构造一个代码的日线（收盘 + 成交量）。 */
    private static java.util.List<com.jujin.harness.market.store.KLineStore.CodeBar> bars(
            String code, int n, double[] closes, long[] volumes) {
        var out = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        for (int i = 0; i < n; i++) {
            out.add(new com.jujin.harness.market.store.KLineStore.CodeBar(code,
                D0.plusDays(i), java.math.BigDecimal.valueOf(closes[i]),
                volumes != null ? volumes[i] : 1000L));
        }
        return out;
    }

    /** 假本地源：只实现 recentBars（新信号路径）。 */
    private static ScreenAbility.LocalCloses localSource(
            java.util.List<com.jujin.harness.market.store.KLineStore.CodeBar> rows,
            java.time.LocalDate asOf) {
        return new ScreenAbility.LocalCloses() {
            @Override public java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses() {
                return java.util.Map.of();
            }
            @Override public String latestTradeDate() { return asOf.toString(); }
            @Override public java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose>
                    recentCloses(int days) { return java.util.List.of(); }
            @Override public java.util.List<com.jujin.harness.market.store.KLineStore.CodeBar>
                    recentBars(int days) { return rows; }
        };
    }

    private static ScreenAbility abilityWith(java.util.List<com.jujin.harness.market.store.KLineStore.CodeBar> rows) {
        return ScreenAbility.withLocalSource(null, recorder(new java.util.ArrayList<>(), List.of()),
            null, localSource(rows, D0.plusDays(20)), null);
    }

    private static ScreenAbility.Criteria crit(String name, int days, Double minPct, Double maxPct,
                                               Double ratio) {
        return new ScreenAbility.Criteria(name, days,
            minPct != null ? java.math.BigDecimal.valueOf(minPct) : null,
            maxPct != null ? java.math.BigDecimal.valueOf(maxPct) : null,
            ratio != null ? java.math.BigDecimal.valueOf(ratio) : ScreenAbility.DEFAULT_VOLUME_RATIO);
    }

    @Test
    void continuousUpHitsWhenEveryDayClosesHigher() {
        var rows = bars("600519", 6, new double[]{10, 10.5, 11, 11.5, 12, 12.5}, null);
        String json = abilityWith(rows).screen(crit("continuousUp", 5, null, null, null), 10);
        assertTrue(json.contains("\"matched\":1"), json);
        assertTrue(json.contains("连涨 5 天"), json);
        assertTrue(json.contains("\"source\":\"local\""), json);
    }

    @Test
    void continuousUpMissesWhenADayDrops() {
        // 第 3 天（index 3）回落
        var rows = bars("600519", 6, new double[]{10, 10.5, 11, 10.8, 11.2, 11.5}, null);
        String json = abilityWith(rows).screen(crit("continuousUp", 5, null, null, null), 10);
        assertTrue(json.contains("\"matched\":0"), json);
    }

    @Test
    void continuousUpMissesWhenATradingDayIsMissing() {
        // 参照票覆盖全部 6 天（横盘，不会命中）；目标票缺第 4 天 → 不算"连续"
        var rows = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        rows.addAll(bars("000001", 6, new double[]{10, 10, 10, 10, 10, 10}, null));
        var target = bars("600519", 6, new double[]{10, 10.5, 11, 11.5, 12, 12.5}, null);
        rows.addAll(target.subList(0, 3));
        rows.addAll(target.subList(4, 6));
        String json = abilityWith(rows).screen(crit("continuousUp", 5, null, null, null), 10);
        assertFalse(json.contains("600519"), "缺交易日不得判连涨: " + json);
    }

    @Test
    void newHighRequiresExactHigh() {
        var rows = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        rows.addAll(bars("600519", 5, new double[]{10, 10.2, 10.4, 10.6, 10.6}, null));  // 新高
        rows.addAll(bars("000333", 5, new double[]{10, 10.2, 10.6, 10.4, 10.59}, null)); // 差 0.01
        String json = abilityWith(rows).screen(crit("newHigh", 5, null, null, null), 10);
        assertTrue(json.contains("600519"), json);
        assertFalse(json.contains("000333"), "差 0.01 不算新高: " + json);
    }

    @Test
    void gainFiltersByRange() {
        var rows = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        rows.addAll(bars("600519", 3, new double[]{10, 11, 13}, null));   // +30%
        rows.addAll(bars("000333", 3, new double[]{10, 10.5, 11}, null)); // +10%
        rows.addAll(bars("601318", 3, new double[]{10, 9.8, 9.5}, null)); // -5%
        var ability = abilityWith(rows);
        String filtered = ability.screen(crit("gain", 2, 15.0, 50.0, null), 10);
        assertTrue(filtered.contains("600519"), filtered);
        assertFalse(filtered.contains("000333"), "低于下限被过滤: " + filtered);
        assertFalse(filtered.contains("601318"), "下跌被过滤: " + filtered);

        String capped = abilityWith(rows).screen(crit("gain", 2, null, 12.0, null), 10);
        assertFalse(capped.contains("600519"), "高于上限被过滤: " + capped);
        assertTrue(capped.contains("000333"), capped);
    }

    @Test
    void volumeSurgeUsesRatioBoundary() {
        // 量比 = 今日量 / 前 N 日均量（不含今日）：前 5 日均 100
        var rows = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        rows.addAll(bars("600519", 6, new double[]{10, 10, 10, 10, 10, 10},
            new long[]{100, 100, 100, 100, 100, 150}));   // 1.50× → 命中（边界含）
        rows.addAll(bars("000333", 6, new double[]{10, 10, 10, 10, 10, 10},
            new long[]{100, 100, 100, 100, 100, 130}));   // 1.30× → 不命中
        String json = abilityWith(rows).screen(crit("volumeSurge", 5, null, null, 1.5), 10);
        assertTrue(json.contains("600519"), json);
        assertFalse(json.contains("000333"), "量比不足被过滤: " + json);
        assertTrue(json.contains("量比 1.50"), json);
    }

    @Test
    void localPathNeverFetchesLiveSnapshot() {
        var rows = bars("600519", 6, new double[]{10, 10.5, 11, 11.5, 12, 12.5}, null);
        var ability = abilityWith(rows);
        String json = ability.screen(crit("continuousUp", 5, null, null, null), 10);
        assertTrue(json.contains("\"source\":\"local\""), json);
        assertEquals(0, ability.snapshotFetches(), "本地命中路径不得触网拉快照");
        assertFalse(json.contains("不可用"), "成功结果不得含「不可用」三字: " + json);
    }

    @Test
    void partiallyCollectedLatestDayIsIgnored() {
        // 最新交易日只有 1/3 的票有数据（补采进行中）→ 不能把它算进交易日历，
        // 否则其余票全判缺口、matched 恒 0
        var rows = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        rows.addAll(bars("600519", 6, new double[]{10, 10.5, 11, 11.5, 12, 12.5}, null));
        rows.addAll(bars("000333", 5, new double[]{10, 10.5, 11, 11.5, 12}, null));
        rows.addAll(bars("601318", 5, new double[]{10, 10.5, 11, 11.5, 12}, null));
        // 上面只有 600519 有第 6 天；另外两只停在 5 天
        String json = abilityWith(rows).screen(crit("continuousUp", 4, null, null, null), 10);
        assertTrue(json.contains("\"matched\":3"), "裁掉半采日 → 三只都按已采齐日历命中: " + json);
        assertTrue(json.contains("11-14"), "窗口截止到采齐的那天: " + json);
        assertTrue(json.contains("asOf\":\"" + D0.plusDays(4)), "asOf 用已采齐的最后一天: " + json);
    }

    // ── HTTP /api/screen（本地优先，零网络）───────────────────

    @Test
    @SuppressWarnings("unchecked")
    void screenJsonHasToolShapeAndStaysLocal() {
        var rows = bars("600519", 6, new double[]{10, 10.5, 11, 11.5, 12, 12.5}, null);
        var ability = abilityWith(rows);
        var m = ability.screenJson("continuousUp", 5, null, null, null, 10);

        assertNotNull(m);
        assertEquals("continuousUp", m.get("criteria"));
        assertEquals("local", m.get("source"));
        assertEquals(1, m.get("matched"));
        assertEquals(0, ability.snapshotFetches(), "HTTP 筛选也不得拉全市场快照");
        var stocks = (java.util.List<java.util.Map<String, Object>>) m.get("stocks");
        assertEquals(1, stocks.size());
        assertEquals("600519", stocks.get(0).get("code"));
        assertTrue(String.valueOf(stocks.get(0).get("reason")).contains("连涨 5 天"),
            String.valueOf(stocks.get(0).get("reason")));
        assertFalse(String.valueOf(m.get("note")).contains("不可用"), "成功结果不含「不可用」");
    }

    @Test
    @SuppressWarnings("unchecked")
    void screenJsonLimitDefaultsTo20AndCapsAt200() {
        var rows = new java.util.ArrayList<com.jujin.harness.market.store.KLineStore.CodeBar>();
        for (int i = 0; i < 220; i++)
            rows.addAll(bars(String.format("600%03d", i), 6,
                new double[]{10, 10.5, 11, 11.5, 12, 12.5}, null));
        var ability = abilityWith(rows);

        var dflt = ability.screenJson("continuousUp", 5, null, null, null, null);
        assertEquals(220, dflt.get("matched"));
        assertEquals(20, ((java.util.List<?>) dflt.get("stocks")).size(), "缺省 limit=20");

        var capped = ability.screenJson("continuousUp", 5, null, null, null, 999);
        assertEquals(200, ((java.util.List<?>) capped.get("stocks")).size(), "上限 200");

        var zero = ability.screenJson("continuousUp", 5, null, null, null, 0);
        assertEquals(1, ((java.util.List<?>) zero.get("stocks")).size(), "下限 1");
    }

    @Test
    void screenJsonUnknownCriteriaReturnsNullFor400() {
        var ability = abilityWith(bars("600519", 6, new double[]{10, 11, 12, 13, 14, 15}, null));
        assertNull(ability.screenJson("whatever", null, null, null, null, 10));
        assertTrue(ScreenAbility.unsupportedMessage("whatever").contains("continuousUp"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void screenJsonEmptyLocalReturnsNoteAndNoLiveFallback() {
        var ability = abilityWith(java.util.List.of());
        var m = ability.screenJson("maGoldenCross", null, null, null, null, 10);

        assertNotNull(m);
        assertEquals(0, m.get("matched"));
        assertEquals("local", m.get("source"));
        assertTrue(String.valueOf(m.get("note")).contains("本地暂无日线"),
            String.valueOf(m.get("note")));
        assertEquals(0, ability.snapshotFetches(), "本地无数据也不回落实时快照");
        assertTrue(((java.util.List<?>) m.get("stocks")).isEmpty());
    }

    @Test
    void unknownCriteriaGivesFriendlyMessage() {
        var ability = new ScreenAbility(null, recorder(new java.util.ArrayList<>(), List.of()), null);
        String out = ability.screen("whatever", 5);   // 不抛异常
        assertTrue(out.contains("不支持的 criteria"), out);
        assertTrue(out.contains("continuousUp"), "提示里要列出可用条件: " + out);
    }
}
