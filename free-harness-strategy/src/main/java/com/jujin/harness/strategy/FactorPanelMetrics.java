package com.jujin.harness.strategy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 因子面板命中/构建计数 — 进程级只读观测，供 /api/metrics 与管理面状态使用。
 *
 * <p>只记"面板层"：命中跳过批量 K 线的次数、冷构建次数/耗时/行数、失败次数。
 * 不侵入回测指标。
 */
public final class FactorPanelMetrics {

    private static final LongAdder HITS = new LongAdder();
    private static final LongAdder MISSES = new LongAdder();
    private static final LongAdder BUILDS = new LongAdder();
    private static final LongAdder BUILD_MS = new LongAdder();
    private static final LongAdder ROWS = new LongAdder();
    private static final LongAdder ERRORS = new LongAdder();

    private FactorPanelMetrics() {}

    static void hit() { HITS.increment(); }
    static void miss() { MISSES.increment(); }
    static void built(long ms, int rows) {
        BUILDS.increment();
        BUILD_MS.add(Math.max(0, ms));
        ROWS.add(rows);
    }
    static void error() { ERRORS.increment(); }

    /** 测试/运维重置。 */
    public static synchronized void reset() {
        HITS.reset(); MISSES.reset(); BUILDS.reset(); BUILD_MS.reset();
        ROWS.reset(); ERRORS.reset();
    }

    public static Map<String, Object> snapshot() {
        var m = new LinkedHashMap<String, Object>();
        long hits = HITS.sum(), misses = MISSES.sum(), builds = BUILDS.sum();
        long lookups = hits + misses;
        m.put("hits", hits);
        m.put("misses", misses);
        m.put("hitRate", lookups > 0 ? (double) hits / lookups : null);
        m.put("builds", builds);
        m.put("buildMs", BUILD_MS.sum());
        m.put("buildRows", ROWS.sum());
        m.put("errors", ERRORS.sum());
        return m;
    }
}
