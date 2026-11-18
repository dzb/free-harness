package com.jujin.harness.backtest.engine;

import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 进程级 K 线缓存管理器 — 由 KLineMarketDataAccess 和 ScoringSignalProvider 共享。
 *
 * <p><b>真 LRU</b>（审计 F-5）：旧实现 ConcurrentHashMap + "按插入序清最旧一半"注释，
 * 但 CHM 迭代序 ≠ 插入/访问时间序 — 驱逐的是任意条目，热数据被误杀 → 驱逐抖动 →
 * 重复全量 DB 查询。现为 accessOrder LinkedHashMap（get/put 都刷新热度），
 * 超 {@value #MAX_ENTRIES} 条即逐条驱逐最久未用。临界区只含 Map 操作（不含 DB 查询），
 * miss 路径的 store.query 在锁外执行。
 *
 * <p>注意自 BatchFactorPipeline 上线后，全量 K 线由批量查询一次加载，
 * 本缓存仅用于逐日快照构建中的补查。工作集天然小于 2000 只，容量足够。
 */
public final class KLineCacheManager {
    private KLineCacheManager() {}

    private static final int MAX_ENTRIES = 5000;

    /** accessOrder=true — 每次 get/put 把条目移到队尾；队首 = 最久未使用。 */
    private static final LinkedHashMap<String, List<KLineBar>> klineCache =
        new LinkedHashMap<>(512, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, List<KLineBar>> eldest) {
                return size() > MAX_ENTRIES;
            }
        };

    public static List<KLineBar> getOrLoad(String code, KLineStore store, Market market,
                                    LocalDate from, LocalDate to) {
        synchronized (klineCache) {
            var cached = klineCache.get(code);
            if (cached != null) return cached;
        }
        var bars = store.query(code, market, KLineStore.Period.DAILY, from, to);
        if (bars != null) {
            synchronized (klineCache) { klineCache.put(code, bars); }
        }
        return bars;
    }

    static List<KLineBar> getOrLoad(String code, KLineStore store, Market market,
                                    LocalDate asOf, int lookbackDays) {
        return getOrLoad(code, store, market, asOf.minusDays(lookbackDays), asOf);
    }

    public static List<KLineBar> get(String code) {
        synchronized (klineCache) { return klineCache.get(code); }
    }

    public static void put(String code, List<KLineBar> bars) {
        if (bars == null) return;
        synchronized (klineCache) { klineCache.put(code, bars); }
    }

    public static int size() {
        synchronized (klineCache) { return klineCache.size(); }
    }

    public static void clear() {
        synchronized (klineCache) { klineCache.clear(); }
    }

    /** 测试钩子：按插入序返回当前键快照。 */
    static List<String> keysInAccessOrder() {
        synchronized (klineCache) { return new ArrayList<>(klineCache.keySet()); }
    }
}
