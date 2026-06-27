package com.jujin.agent.app;

import com.jujin.agent.data.AgentConfig;
import com.jujin.agent.data.AgentEvent;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks.
 */
public final class AppModule implements Module2 {

    private static final List<SseEmitter> CONNECTED = new CopyOnWriteArrayList<>();

    private final AgentConfig config;
    public AppModule(AgentConfig config) { this.config = config; }

    @Override
    public void bind(Binder b) {
        b.bind(AgentConfig.class).to(config);

        // ── SSE event stream ────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/events/stream", ctx -> {
                try (var emitter = ctx.sse()) {
                    CONNECTED.add(emitter);
                    emitter.send("{\"type\":\"connected\"}");
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.sleep(15000);
                        emitter.send("{\"type\":\"heartbeat\"}");
                    }
                } catch (Exception ignored) {
                    // Client disconnected
                }
            }));

        // Subscribe EventBus → broadcast to all SSE clients
        b.contribute(RuntimeHook.class).add("app.events", new RuntimeHook() {
            @Override
            public void start(Container c) {
                c.get(EventBus.class).subscribe(AgentEvent.class, event -> {
                    String sse = event.toSse();
                    for (var emitter : CONNECTED) {
                        try { emitter.send(sse); } catch (Exception ignored) {
                            CONNECTED.remove(emitter);
                        }
                    }
                });
            }
        });

        // ── Static frontend (SPA fallthrough) ───────────────
        b.contribute(StaticResourceMount.class)
            .add(StaticResourceMount.classpath("/", "/frontend").fallthrough(true));
    }
}
