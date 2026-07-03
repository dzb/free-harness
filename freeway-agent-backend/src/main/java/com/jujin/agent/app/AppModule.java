package com.jujin.agent.app;

import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.WebhookClient;
import com.jujin.freeway.http.filter.ExceptionMapper;
import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks.
 */
public final class AppModule implements ModuleEx {

    private static final List<SseEmitter> CONNECTED =
        new CopyOnWriteArrayList<>();

    @Override
    public void bind(Binder binder) {
        // ── User profile ─────────────────────────────────────
        binder.bind(ProfileStore.class).to(ProfileStore.class);
        var routes = binder.contribute(Route.class);
        routes.add(Route.get("/api/profile", ProfileHandlers.GetProfile.class));
        routes.add(Route.put("/api/profile", ProfileHandlers.PutProfile.class));

        // ── SSE event stream ────────────────────────────────
        binder.contribute(Route.class).add(
            Route.get("/api/events/stream", ctx -> {
                SseEmitter emitter = null;
                try {
                    emitter = ctx.sse();
                    CONNECTED.add(emitter);
                    emitter.send("{\"type\":\"connected\"}");
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.sleep(15000);
                        emitter.send("{\"type\":\"heartbeat\"}");
                    }
                } catch (Exception ignored) {
                    // Client disconnected or server shutting down
                } finally {
                    if (emitter != null) CONNECTED.remove(emitter);
                }
            })
        );

        // Subscribe EventBus → broadcast (SSE + WebHook)
        binder.contribute(RuntimeHook.class).add(
            "app.events",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    c.get(EventBus.class).subscribe(AgentEvent.class, event -> {
                        String sse = event.toSse();
                        for (var emitter : CONNECTED) {
                            try {
                                emitter.send(sse);
                            } catch (Exception ignored) {
                                CONNECTED.remove(emitter);
                            }
                        }
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = toNotify(event);
                        if (msg != null) WebhookClient.send(msg);
                    });
                }

                private String toNotify(AgentEvent event) {
                    return switch (event) {
                        case AgentEvent.DiagnosisDone d -> "诊股完成: " +
                            d.code() +
                            " " +
                            d.decision() +
                            " (" +
                            d.confidence() +
                            "%)";
                        case AgentEvent.DiagnosisFailed f -> "诊股失败: " +
                            f.code() +
                            " — " +
                            f.error();
                        case AgentEvent.DataCollectDone d -> "数据采集: " +
                            d.collected() +
                            " 条";
                        case AgentEvent.DataCollectFailed f -> "采集失败: " +
                            f.error();
                        case AgentEvent.FreshnessAlert a -> "数据新鲜度: " +
                            a.code() +
                            " 最新K线: " +
                            a.latestDate();
                        case AgentEvent.PriceAlert a -> "价格预警: " +
                            a.name() +
                            "(" + a.code() + ") " +
                            a.direction() + " " +
                            a.targetPrice().toString();
                        default -> null;
                    };
                }
            }
        ).before("data.warmup");

        // ── Unified error handling ──────────────────────────
        binder.contribute(ExceptionMapper.class).add((ctx, ex) -> {
            var msg = Map.of("error",
                ex.getMessage() != null ? ex.getMessage() : "internal error");
            ctx.sendJson(500, msg);
            return true;
        });

        // ── Health checks (aggregated at /health by HealthFilter) ──
        binder.contribute(HealthCheck.class).add("server", () -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", "ok");
            return m;
        });

        // ── Static frontend (SPA fallthrough) ───────────────
        binder
            .contribute(StaticResourceMount.class)
            .add(
                StaticResourceMount.classpath("/", "/frontend").fallthrough(
                    true
                )
            );
    }
}
