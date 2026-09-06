package com.jujin.harness.backtest;

import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import java.time.LocalDate;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;


/**
 * 进程级 K 线缓存管理器 — 由 KlineMarketDataAccess 和 ScoringSignalProvider 共享。
 *
 * <p>使用 {@link ConcurrentHashMap}，读操作为无锁 O(1)。
 * 写入时检查容量上限（默认 5000 条 = 全 A 股），超限时清除最旧一半条目。
 *
 * <p>注意：自 BatchFactorPipeline 上线后，全量 K 线由批量查询一次加载，
 * 本缓存仅用于逐日快照构建中的补查。工作集天然小于 2000 只，容量足够。
 */
public final class KLineCacheManager {
    private KLineCacheManager() {}

    private static final int MAX_ENTRIES = 5000;
    private static final ConcurrentHashMap<String, List<KLineBar>> klineCache = new ConcurrentHashMap<>();

    public static List<KLineBar> getOrLoad(String code, KlineStore store, Market market,
                                    LocalDate from, LocalDate to) {
        var bars = klineCache.get(code);
        if (bars != null) return bars;

        bars = store.query(code, market, KlineStore.Period.DAILY, from, to);
        if (bars != null) {
            maybeEvict();
            klineCache.put(code, bars);
        }
        return bars;
    }

    static List<KLineBar> getOrLoad(String code, KlineStore store, Market market,
                                    LocalDate asOf, int lookbackDays) {
        return getOrLoad(code, store, market, asOf.minusDays(lookbackDays), asOf);
    }

    public static List<KLineBar> get(String code) {
        return klineCache.get(code);
    }

    public static void put(String code, List<KLineBar> bars) {
        if (bars != null) {
            maybeEvict();
            klineCache.put(code, bars);
        }
    }

    public static int size() { return klineCache.size(); }

    public static void clear() { klineCache.clear(); }

    private static void maybeEvict() {
        if (klineCache.size() < MAX_ENTRIES) return;
        // 清除最旧一半条目：迭代器按插入顺序，remove 前 N/2 个
        int toRemove = klineCache.size() / 2;
        int removed = 0;
        var it = klineCache.keySet().iterator();
        while (it.hasNext() && removed < toRemove) {
            it.next();
            it.remove();
            removed++;
        }
    }
}
