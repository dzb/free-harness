package com.jujin.agent.scheduler;

import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.analyst.DiagnosisStoreV2;
import com.jujin.agent.data.FundamentalsRefreshService;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.SectorDerivedService;
import com.jujin.agent.data.WatchlistStore;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.SectorCollector;
import com.jujin.agent.strategy.BatchDiagnosisService;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Unified scheduler — single daemon thread, 5 daily cron-like tasks.
 *
 * <pre>
 * 09:00  pre_market     盘前数据刷新
 * 15:30  data_collect   收盘采集 (K线+板块+基本面)
 * 17:00  auto_diag      自动诊股
 * 20:30  batch_score    批量评分
 * 06:00  auto_reflect   记忆反思
 * </pre>
 */
public final class SchedulerModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerModule.class);

    /** Shared task status — visible to status route. */
    static final Map<String, String> taskStatus = new ConcurrentHashMap<>();

    private static long minutesUntil(int h, int m) {
        var now = LocalTime.now();
        long target = h * 60L + m;
        long current = now.getHour() * 60L + now.getMinute();
        long delay = target - current;
        return delay <= 0 ? delay + 24 * 60 : delay;
    }

    @Override
    public void bind(Binder b) {

        b.contribute(RuntimeHook.class).add("scheduler", new RuntimeHook() {
            private ScheduledExecutorService exec;

            @Override public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "jujin-scheduler");
                    t.setDaemon(true);
                    return t;
                });

                schedule(c, "data_collect",  minutesUntil(15, 30), () -> collect(c));
                schedule(c, "auto_diag",     minutesUntil(17, 0),  () -> diagnose(c));
                schedule(c, "batch_score",   minutesUntil(20, 30), () -> batchScore(c));
                schedule(c, "auto_reflect",   minutesUntil(6, 0),   () -> reflect(c));
                schedule(c, "pre_market",    minutesUntil(9, 0),   () -> preMarket(c));

                LOG.info("Scheduler started: 5 tasks registered");
                taskStatus.put("_status", "running");
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
                taskStatus.put("_status", "stopped");
            }

            private void schedule(Container c, String name, long delayMinutes, Runnable task) {
                taskStatus.put(name, "scheduled in " + delayMinutes + " min");
                exec.scheduleAtFixedRate(() -> {
                    try {
                        task.run();
                        taskStatus.put(name, "ok @" + java.time.LocalTime.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                    } catch (Exception e) {
                        LOG.warn("[scheduler] {} failed: {}", name, e.getMessage());
                        taskStatus.put(name, "error: " + e.getMessage());
                    }
                }, delayMinutes, 24 * 60, TimeUnit.MINUTES);
            }
        });

        // Status route
        b.contribute(Route.class).add(
            Route.get("/api/scheduler/status", ctx -> {
                var m = new LinkedHashMap<>(taskStatus);
                ctx.sendJson(200, m);
            })
        );
    }

    // ── task bodies ──────────────────────────────────────────

    static void collect(Container c) {
        var col = c.get(DataCollector.class);
        var sec = c.get(SectorCollector.class);
        var derived = c.get(SectorDerivedService.class);
        var refresh = c.get(FundamentalsRefreshService.class);
        var wl = c.get(WatchlistStore.class);

        int n = col.collectAll();
        int s = sec.collectAll();
        if (s == 0) s = derived.deriveAndStore();
        var stocks = wl.load(Market.CN);
        refresh.resetBatch();
        for (String code : stocks) refresh.ensureFresh(code);
        LOG.info("Daily collect: {} K-line + {} sectors + {} fundamentals", n, s, stocks.size());
    }

    static void diagnose(Container c) {
        var g = c.get(AnalyseGraph.class);
        var store = c.get(DiagnosisStoreV2.class);
        var stocks = c.get(WatchlistStore.class).load(Market.CN);
        for (String code : stocks) {
            try { store.save(g.diagnoseLight(code, Market.CN), Market.CN, "value"); }
            catch (Exception ignored) {}
        }
    }

    static void batchScore(Container c) {
        var svc = c.get(BatchDiagnosisService.class);
        if (!svc.isRunning()) svc.run();
        LOG.info("Batch scoring triggered");
    }

    static void reflect(Container c) {
        c.get(AnalyseGraph.class).resolveAllPending();
    }

    static void preMarket(Container c) {
        var refresh = c.get(FundamentalsRefreshService.class);
        var wl = c.get(WatchlistStore.class);
        refresh.resetBatch();
        var stocks = wl.load(Market.CN);
        for (String code : stocks) refresh.ensureFresh(code);
        LOG.info("Pre-market refresh: {} stocks", stocks.size());
    }
}
