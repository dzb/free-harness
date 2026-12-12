package com.jujin.harness.kernel;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 后台任务指标（进程级）：按 kind 记录 submitted/started/completed/failed/rejected/active。
 *
 * <p>轻量静态计数器；{@link #reset()} 供测试/运维清零。
 */
public final class BackgroundTaskMetrics {

    public static final String BACKTEST = "backtest";
    public static final String BACKFILL = "backfill";

    private static final class Counters {
        final LongAdder submitted = new LongAdder();
        final LongAdder started = new LongAdder();
        final LongAdder completed = new LongAdder();
        final LongAdder failed = new LongAdder();
        final LongAdder rejected = new LongAdder();
        final LongAdder active = new LongAdder();
    }

    private static final Map<String, Counters> COUNTERS = new ConcurrentHashMap<>();

    private BackgroundTaskMetrics() {}

    private static Counters c(String kind) {
        return COUNTERS.computeIfAbsent(kind, k -> new Counters());
    }

    public static void submitted(String kind) { c(kind).submitted.increment(); }
    public static void started(String kind) { c(kind).started.increment(); }
    public static void completed(String kind) { c(kind).completed.increment(); }
    public static void failed(String kind) { c(kind).failed.increment(); }
    public static void rejected(String kind) { c(kind).rejected.increment(); }
    public static void activeInc(String kind) { c(kind).active.increment(); }
    public static void activeDec(String kind) { c(kind).active.decrement(); }

    /** kind → {submitted,started,completed,failed,rejected,active}。 */
    public static Map<String, Object> snapshot() {
        var out = new LinkedHashMap<String, Object>();
        COUNTERS.forEach((kind, v) -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("submitted", v.submitted.sum());
            m.put("started", v.started.sum());
            m.put("completed", v.completed.sum());
            m.put("failed", v.failed.sum());
            m.put("rejected", v.rejected.sum());
            m.put("active", v.active.sum());
            out.put(kind, m);
        });
        return out;
    }

    public static void reset() {
        COUNTERS.clear();
    }
}
