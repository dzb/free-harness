package com.jujin.freeway.agent.data;

import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.*;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bridges Freeway EventBus events to frontend via SSE.
 * Frontend connects to GET /api/events/stream and receives
 * real-time collection/diagnosis notifications.
 */
public final class EventsModule implements Module2 {

    // Concurrent list of active SSE emitters
    private static final List<SseEmitter> CONNECTED = new CopyOnWriteArrayList<>();

    @Override
    public void bind(Binder b) {
        // SSE endpoint for frontend to receive events
        b.contribute(Route.class)
            .add(Route.get("/api/events/stream", ctx -> {
                try (var emitter = ctx.sse()) {
                    CONNECTED.add(emitter);
                    emitter.send("{\"type\":\"connected\"}");
                    // Keep connection alive until client disconnects
                    while (!Thread.currentThread().isInterrupted()) {
                        Thread.sleep(15000);
                        emitter.send("{\"type\":\"heartbeat\"}");
                    }
                } catch (Exception ignored) {
                    // Client disconnected
                }
            }));

        // Subscribe to EventBus and forward to all connected clients
        b.contribute(RuntimeHook.class).add("events.subscriber", new RuntimeHook() {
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
    }
}
