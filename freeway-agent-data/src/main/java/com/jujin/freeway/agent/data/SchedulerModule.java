package com.jujin.freeway.agent.data;

import com.jujin.freeway.agent.data.db.DataCollector;
import com.jujin.freeway.agent.data.db.KlineStore;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Scheduled tasks: auto K-line collection, data freshness check.
 * Runs after market close (15:30 Beijing time) daily.
 */
public final class SchedulerModule implements Module2 {

    private static final LocalTime COLLECT_TIME = LocalTime.of(15, 30);

    @Override
    public void bind(Binder b) {
        // ── Data freshness endpoint ────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/data/freshness", ctx -> {
                var repo = new KlineStore(java.nio.file.Path.of(System.getProperty("user.home"), ".freeway-agent"));
                var lastDate = repo.latestDate("600519");
                boolean fresh = lastDate.map(d ->
                    !d.isBefore(LocalDate.now().minusDays(1))).orElse(false);
                ctx.sendJson(200, Map.of(
                    "fresh", fresh,
                    "latestKLine", lastDate.map(LocalDate::toString).orElse("none"),
                    "today", LocalDate.now().toString()));
            }));

        // ── Scheduled auto-collect ─────────────────────────
        b.contribute(RuntimeHook.class).add("scheduler", new RuntimeHook() {
            private java.util.concurrent.ScheduledExecutorService executor;

            @Override
            public void start(Container c) {
                executor = Executors.newSingleThreadScheduledExecutor();
                long delay = computeDelayTo(COLLECT_TIME);
                executor.scheduleAtFixedRate(() -> {
                    try {
                        var collector = c.get(DataCollector.class);
                        int n = collector.collectAll();
                        System.out.println("[scheduler] Auto-collected " + n + " K-line bars");
                        // Check price alerts
                        var alerts = c.get(AlertService.class);
                        var quoteClient = new TencentQuoteClient();
                        var triggered = alerts.check(quoteClient);
                        for (var a : triggered) {
                            c.get(EventBus.class).publish("alert:" + a.code(),
                                "价格预警: " + a.name() + "(" + a.code() + ") "
                                + a.direction() + " " + a.targetPrice());
                        }
                    } catch (Exception e) {
                        System.err.println("[scheduler] Failed: " + e.getMessage());
                    }
                }, delay, 60, TimeUnit.MINUTES);
            }

            @Override
            public void stop(Container c) {
                if (executor != null) executor.shutdownNow();
            }
        });
    }

    private static long computeDelayTo(LocalTime target) {
        LocalTime now = LocalTime.now();
        long minutesUntil = target.toSecondOfDay() / 60 - now.toSecondOfDay() / 60;
        if (minutesUntil <= 0) minutesUntil += 24 * 60;
        return minutesUntil;
    }
}
