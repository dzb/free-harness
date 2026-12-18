package com.jujin.harness.strategy;

import java.time.LocalDate;
import java.util.*;

/**
 * 跨策略共享因子缓存 — 同一日期的因子只算一次，多策略重用。
 *
 * <p>Key: (date, code, publishLagDays)，Value: StockFactors。
 * LRU 淘汰策略：最大 5000×3 = 15000 条目（约 3 个日期的完整因子）。
 * 命中选择性地比重新计算快 ~100 倍（跳过 K 线加载 + 全因子计算）。
 *
 * <p>线程安全：所有读写操作 synchronized。
 * 全局单例通过 {@link #GLOBAL} 访问。
 */
public final class FactorCache {

    /** 全局单例 — 跨策略共享。 */
    public static final FactorCache GLOBAL = new FactorCache();

    /** 最大缓存条目数。15000 = 5000 股 × 3 个日期。 */
    private static final int MAX_ENTRIES = 15_000;

    /** LRU 缓存 — access-order=true，自动淘汰最久未使用的条目。 */
    private final LinkedHashMap<String, StockFactors> cache;

    private FactorCache() {
        this.cache = new LinkedHashMap<>(MAX_ENTRIES, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, StockFactors> eldest) {
                return size() > MAX_ENTRIES;
            }
        };
    }

    private static String key(String code, LocalDate asOf, int publishLagDays) {
        String rev = com.jujin.harness.kernel.FactorPanelRevision.current(
            com.jujin.harness.kernel.DataLayout.runtimeDir());
        String cal = com.jujin.harness.market.CalibrationSettings
            .fingerprint("value.", "aigu.", "collect.");
        return code + "|" + asOf + "|lag=" + publishLagDays + "|rev=" + rev + "|cal=" + cal;
    }

    public synchronized Optional<StockFactors> get(String code, LocalDate asOf, int publishLagDays) {
        var factors = cache.get(key(code, asOf, publishLagDays));
        return factors != null ? Optional.of(factors) : Optional.empty();
    }

    public synchronized void put(String code, LocalDate asOf, int publishLagDays,
                                  StockFactors factors) {
        cache.put(key(code, asOf, publishLagDays), factors);
    }

    public synchronized void putAll(Map<String, StockFactors> byCode, LocalDate asOf,
                                     int publishLagDays) {
        for (var e : byCode.entrySet()) {
            cache.put(key(e.getKey(), asOf, publishLagDays), e.getValue());
        }
    }


    public synchronized void clear() { cache.clear(); }

    public synchronized int size() { return cache.size(); }
}
