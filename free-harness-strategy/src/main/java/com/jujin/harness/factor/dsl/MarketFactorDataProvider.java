package com.jujin.harness.factor.dsl;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.normalize.Canonical;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 生产数据视图 v1：K 线（QFQ）+ 基本面（按可见日截断）。
 *
 * <p>暂不可用字段（估值/股息/市值/分组）返回 null，不伪造；见 docs/factor-dsl.md §5。
 */
public final class MarketFactorDataProvider implements FactorDataProvider {

    /** 同步 LRU（LinkedHashMap accessOrder），按条目数和估算字节双重淘汰最久未用。 */
    static final class LruMap<K, V> extends LinkedHashMap<K, V> {
        private final int max;
        private final long maxBytes;
        private final java.util.function.ToLongFunction<V> weigher;
        private long bytes;

        LruMap(int max) {
            this(max, Long.MAX_VALUE, null);
        }

        LruMap(int max, long maxBytes, java.util.function.ToLongFunction<V> weigher) {
            super(16, 0.75f, true);
            this.max = Math.max(1, max);
            this.maxBytes = Math.max(1, maxBytes);
            this.weigher = weigher == null ? v -> 0L : weigher;
        }

        @Override public synchronized V get(Object key) { return super.get(key); }

        @Override public synchronized V put(K key, V value) {
            V old = super.remove(key);
            if (old != null) bytes -= weigher.applyAsLong(old);
            if (value == null) return null;
            super.put(key, value);
            bytes += weigher.applyAsLong(value);
            trim();
            return old;
        }

        @Override public synchronized V computeIfAbsent(K key,
                java.util.function.Function<? super K, ? extends V> fn) {
            V v = super.get(key);
            if (v != null) return v;
            v = fn.apply(key);
            if (v != null) put(key, v);
            return v;
        }

        private void trim() {
            var it = entrySet().iterator();
            while (it.hasNext() && (size() > max || bytes > maxBytes)) {
                var e = it.next();
                bytes -= weigher.applyAsLong(e.getValue());
                it.remove();
            }
            if (bytes < 0) bytes = 0;
        }

        @Override public synchronized void clear() { super.clear(); bytes = 0; }
        @Override public synchronized int size() { return super.size(); }
        synchronized long bytes() { return bytes; }
        @Override public synchronized String toString() {
            return "LruMap(size=" + super.size() + ", max=" + max + ", bytes=" + bytes
                + ", maxBytes=" + maxBytes + ")";
        }
    }

    private final KLineStore kline;
    private final FundamentalsStore fundamentals;
    private final AdjustmentFactorStore factors;
    private final java.util.function.Supplier<List<String>> universe;
    /**
     * 有界 LRU（线程安全）：上限对齐 E5a 全市场上限 6000，避免 6000 代码全量运行
     * 每日期 thrash；超出单次运行的最大 universe 时淘汰最久未用，内存有上界。
     */
    private static final int BAR_CACHE_MAX = 6000;
    private static final int FACTOR_CACHE_MAX = 6000;
    private static final int FIN_CACHE_MAX = 6000;
    private static final long BAR_CACHE_BYTES =
        Long.getLong("factor.run.barCacheBytes", 1024L * 1024 * 1024);
    private static final long FACTOR_CACHE_BYTES =
        Long.getLong("factor.run.factorCacheBytes", 256L * 1024 * 1024);
    private static final long FIN_CACHE_BYTES =
        Long.getLong("factor.run.finCacheBytes", 64L * 1024 * 1024);

    private final Map<String, List<KLineBar>> bars = new LruMap<>(BAR_CACHE_MAX,
        BAR_CACHE_BYTES, list -> 64L + list.size() * 160L);
    private final Map<String, java.util.TreeMap<LocalDate, Double>> factorMaps =
        new LruMap<>(FACTOR_CACHE_MAX, FACTOR_CACHE_BYTES,
            map -> 64L + map.size() * 48L);
    private final Map<String, List<FinDataEntity>> fins = new LruMap<>(FIN_CACHE_MAX,
        FIN_CACHE_BYTES, list -> 64L + list.size() * 256L);
    private volatile LocalDate rangeStart;
    private volatile LocalDate rangeEnd;
    private volatile int lookbackDays = 500;

    public MarketFactorDataProvider(KLineStore kline, FundamentalsStore fundamentals,
                                    AdjustmentFactorStore factors,
                                    java.util.function.Supplier<List<String>> universe) {
        this.kline = kline;
        this.fundamentals = fundamentals;
        this.factors = factors;
        this.universe = universe;
    }

    @Override
    public void beginRange(String start, String end) {
        this.rangeStart = LocalDate.parse(start);
        this.rangeEnd = LocalDate.parse(end);
        bars.clear();
        factorMaps.clear();
        fins.clear();
    }

    @Override
    public void setLookbackDays(int days) {
        this.lookbackDays = Math.max(1, Math.min(900, days));
    }

    private static int prefetchMinCodes() {
        String raw = System.getProperty("factor.run.prefetchMinCodes");
        if (raw != null && !raw.isBlank()) {
            try { return Math.max(1, Integer.parseInt(raw.strip())); }
            catch (NumberFormatException ignored) { }
        }
        return 300;
    }

    @Override
    public void prefetch(List<String> codes) {
        if (codes == null || codes.size() < prefetchMinCodes()
                || rangeStart == null || rangeEnd == null) return;
        // 分析层按需预热：只有进入大批量预取的因子运行才触发（小样本继续逐码懒加载）。
        com.jujin.harness.market.analytics.AnalyticsWarmup.request("factor-run");
        var wanted = new LinkedHashSet<String>(codes);
        LocalDate from = rangeStart.minusDays(lookbackDays);
        LocalDate to = rangeEnd;
        if (kline != null) {
            try {
                var batch = kline.batchQuery(Market.CN, KLineStore.Period.DAILY, from, to,
                    KLineStore.ADJUST_NONE);
                if (batch.stockCount() > 0) {
                    for (String code : wanted) bars.put(code, batch.forCode(code));
                }
            } catch (RuntimeException ignored) {
                // 批量预取失败不阻断运行：求值时按 code 懒加载回退
            }
        }
        if (factors != null) {
            try {
                var byCode = factors.factorsByRange(Market.CN, from, to);
                if (byCode != null) {
                    for (String code : wanted) {
                        var map = new TreeMap<LocalDate, Double>();
                        var list = byCode.get(code);
                        if (list != null) {
                            for (var f : list) {
                                if (f.tradeDate() != null && f.factor() != null
                                        && f.factor().signum() > 0
                                        && !f.tradeDate().isBefore(from)
                                        && !f.tradeDate().isAfter(to)) {
                                    map.put(f.tradeDate(), f.factor().doubleValue());
                                }
                            }
                        }
                        factorMaps.put(code, map);
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (fundamentals != null) {
            try {
                var all = fundamentals.queryRowsByCode();
                if (all != null && !all.isEmpty()) {
                    for (String code : wanted) {
                        fins.put(code, all.getOrDefault(code, List.of()));
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public List<String> tradingDates(String start, String end) {
        LocalDate s = LocalDate.parse(start), e = LocalDate.parse(end);
        var out = new ArrayList<String>();
        var index = barsOf("000300", s.minusDays(10), e);
        if (index.isEmpty()) {
            var codes = universeCodes(1);
            if (!codes.isEmpty()) index = barsOf(codes.get(0), s.minusDays(10), e);
        }
        for (var b : index) {
            if (!b.date().isBefore(s) && !b.date().isAfter(e)) out.add(b.date().toString());
        }
        return out;
    }

    @Override
    public List<String> universeCodes(int limit) {
        try {
            return universe.get().stream().limit(Math.max(1, limit)).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    @Override
    public boolean hasData(String code, String start, String end) {
        LocalDate s = LocalDate.parse(start), e = LocalDate.parse(end);
        for (var b : barsOf(code, s.minusDays(10), e)) {
            if (!b.date().isBefore(s) && !b.date().isAfter(e)) return true;
        }
        return false;
    }

    /**
     * 一次加载 code 在作为范围 + 500 天回看内的 raw 序列，并按**截至 rangeEnd 的因子**
     * 逐日复权（PIT：不使用未来分红/送转）。缓存按 code，键有界（≤ codes 数）。
     */
    private List<KLineBar> barsOf(String code, LocalDate from, LocalDate to) {
        String key = rangeStart == null ? code + "|" + from + "|" + to : code;
        return bars.computeIfAbsent(key, c -> {
            LocalDate start = rangeStart != null
                ? rangeStart.minusDays(lookbackDays) : from.minusDays(lookbackDays);
            LocalDate end = rangeEnd != null ? rangeEnd : to;
            try {
                return kline.query(c, start, end, KLineStore.ADJUST_NONE);
            } catch (RuntimeException e) {
                return List.of();
            }
        });
    }

    /**
     * as-of 复权：raw(t) × f(t)/f(asOf)，因子只取 ≤ 当日（不看到 asOf 之后的未来分红）。
     * 因子缺失时返回 raw（不伪造复权）。
     */
    private Double adjusted(String code, KLineBar bar, LocalDate asOf, String field) {
        double raw = field.equals("open") ? bar.open().doubleValue()
            : field.equals("high") ? bar.high().doubleValue()
            : field.equals("low") ? bar.low().doubleValue()
            : bar.close().doubleValue();
        var map = factorMap(code);
        if (map == null || map.isEmpty() || asOf == null) return raw;
        var ft = map.floorEntry(bar.date());
        var fd = map.floorEntry(asOf);
        if (ft == null || fd == null || fd.getValue() == 0) return raw;
        return raw * ft.getValue() / fd.getValue();
    }

    private java.util.TreeMap<LocalDate, Double> factorMap(String code) {
        return factorMaps.computeIfAbsent(code, c -> {
            var map = new java.util.TreeMap<LocalDate, Double>();
            if (factors == null) return map;
            try {
                LocalDate factorFrom = rangeStart == null ? null
                    : rangeStart.minusDays(lookbackDays);
                LocalDate factorTo = rangeEnd;
                for (var f : factors.factors(c, Market.CN, factorFrom, factorTo)) {
                    if (f.tradeDate() != null && f.factor() != null
                        && f.factor().signum() > 0
                        && (factorFrom == null || !f.tradeDate().isBefore(factorFrom))
                        && (factorTo == null || !f.tradeDate().isAfter(factorTo))) {
                        map.put(f.tradeDate(), f.factor().doubleValue());
                    }
                }
            } catch (RuntimeException ignored) { }
            return map;
        });
    }

    private record Bar(LocalDate date, java.math.BigDecimal open, java.math.BigDecimal high,
                       java.math.BigDecimal low, java.math.BigDecimal close,
                       long volume, java.math.BigDecimal amount) implements KLineBar {}

    @Override
    public Double value(String code, String date, String field) {
        LocalDate d = LocalDate.parse(date);
        switch (field) {
            case "open", "high", "low", "close" -> {
                var bar = barOn(code, d);
                return bar == null ? null : adjusted(code, bar, d, field);
            }
            case "pre_close" -> {
                var prev = prevBar(code, d);
                return prev == null ? null : adjusted(code, prev, d, "close");
            }
            case "return_1d" -> {
                var bar = barOn(code, d);
                var prev = prevBar(code, d);
                if (bar == null || prev == null) return null;
                Double cur = adjusted(code, bar, d, "close");
                Double pre = adjusted(code, prev, d, "close");
                if (cur == null || pre == null || pre == 0) return null;
                return cur / pre - 1;
            }
            case "volume" -> {
                var bar = barOn(code, d);
                return bar == null ? null : (double) Canonical.toShares(code, bar.volume());
            }
            case "amount" -> {
                var bar = barOn(code, d);
                return bar == null || bar.amount() == null ? null : bar.amount().doubleValue();
            }
            case "vwap" -> {
                var bar = barOn(code, d);
                if (bar == null || bar.volume() == 0 || bar.amount() == null) return null;
                long shares = Canonical.toShares(code, bar.volume());
                return shares == 0 ? null : bar.amount().doubleValue() / (double) shares;
            }
            case "roe", "gross_margin", "net_margin", "debt_ratio", "current_ratio",
                 "revenue", "net_profit", "eps_growth", "revenue_growth" -> {
                return fundamental(code, d, field);
            }
            default -> {
                return null;   // 暂不可用字段：pe/pb/ps/turnover/dividend/market_cap/...
            }
        }
    }

    @Override
    public String category(String code, String date, String field) {
        // v1 无 PIT 行业/板块来源：返回 null（文档明确不用当前值回填）
        return null;
    }

    @Override
    public List<Double> series(String code, String date, String field, int n) {
        var list = barsOf(code, LocalDate.parse(date).minusDays(lookbackDays), LocalDate.parse(date));
        int idx = -1;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).date().toString().equals(date)) { idx = i; break; }
        }
        if (idx < 0 || idx - n + 1 < 0) return null;
        var out = new ArrayList<Double>(n);
        for (int i = idx - n + 1; i <= idx; i++) {
            var bar = list.get(i);
            Double v;
            switch (field) {
                case "open", "high", "low", "close" ->
                    v = adjusted(code, bar, LocalDate.parse(date), field);
                case "pre_close" -> {
                    var prev = prevBar(code, bar.date());
                    v = prev == null ? null
                        : adjusted(code, prev, LocalDate.parse(date), "close");
                }
                case "return_1d" -> {
                    var prev = prevBar(code, bar.date());
                    Double cur = adjusted(code, bar, LocalDate.parse(date), "close");
                    Double pre = prev == null ? null
                        : adjusted(code, prev, LocalDate.parse(date), "close");
                    v = cur == null || pre == null || pre == 0 ? null : cur / pre - 1;
                }
                default -> v = value(code, bar.date().toString(), field);
            }
            if (v == null) return null;
            out.add(v);
        }
        return out;
    }

    private KLineBar barOn(String code, LocalDate d) {
        var list = barsOf(code, d.minusDays(lookbackDays), d);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).date().equals(d)) return list.get(i);
        }
        return null;
    }

    private KLineBar prevBar(String code, LocalDate d) {
        var list = barsOf(code, d.minusDays(500), d);
        KLineBar prev = null;
        for (var b : list) if (b.date().isBefore(d)) prev = b;
        return prev;
    }

    private List<FinDataEntity> finRows(String code) {
        return fins.computeIfAbsent(code, c -> {
            try {
                return fundamentals.queryRowsAllRevisions(c);
            } catch (RuntimeException e) {
                return List.of();
            }
        });
    }

    /** 与 BatchFactorPipeline.historyLines 同口径：先按 observed_date 判断版本可见性，再取最新报告期。 */
    static FinDataEntity latestVisibleFundamental(List<FinDataEntity> rows, LocalDate asOf) {
        FinDataEntity latest = null;
        for (var r : rows) {
            if (r.reportDate() == null) continue;
            boolean visible;
            if (r.observedDate() != null) {
                visible = !r.observedDate().isAfter(asOf);
            } else if (r.publishDate() != null) {
                visible = !r.publishDate().isAfter(asOf);
            } else {
                visible = !r.reportDate().isAfter(asOf.minusDays(90));
            }
            if (!visible) continue;
            if (latest == null || r.reportDate().isAfter(latest.reportDate())) latest = r;
        }
        return latest;
    }

    private Double fundamental(String code, LocalDate asOf, String field) {
        var latest = latestVisibleFundamental(finRows(code), asOf);
        if (latest == null) return null;
        return switch (field) {
            // 东财口径为百分比（15.2 表示 15.2%）；DSL 统一比率（0.152），current_ratio 例外。
            case "roe" -> ratio(latest.roe());
            case "gross_margin" -> ratio(latest.grossMargin());
            case "net_margin" -> ratio(latest.netMargin());
            case "debt_ratio" -> ratio(latest.debtRatio());
            case "current_ratio" -> dec(latest.currentRatio());
            // revenue/net_profit 为东财原始金额（元），不缩放。
            case "revenue" -> dec(latest.revenue());
            case "net_profit" -> dec(latest.netProfit());
            case "eps_growth" -> ratio(latest.profitYoy());
            case "revenue_growth" -> ratio(latest.revenueYoy());
            default -> null;
        };
    }

    private static Double dec(java.math.BigDecimal v) {
        return v == null ? null : v.doubleValue();
    }

    /** 百分比 → 比率。 */
    private static Double ratio(java.math.BigDecimal v) {
        return v == null ? null : v.doubleValue() / 100.0;
    }
}
