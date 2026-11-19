package com.jujin.harness.app.web;

import com.jujin.harness.market.notification.NotificationEvent;
import com.jujin.harness.infra.notification.WebhookClient;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.event.EventBus;

/**
 * 事件流域装配（审计 2026-11-19 S1：从 AppModule 拆出）。
 *
 * <p>职责：SseHub 广播 + webhook 文本映射（经 {@link NotificationFormatter}）。
 * 归属（2026-11-19 S3-1 收口）：{@code NotificationEvent} 驻 market.notification
 * （低层事件契约，market/diagnosis 只发布事件）；{@code WebhookClient} 驻
 * infra.notification（发送基础设施）；本模块消费事件并统一映射 webhook 文本。
 */
public final class EventStreamModule implements ModuleEx {

    @Override
    public void bind(Binder binder) {
        // ── SSE hub（审计 2026-11-19 F3：连接表从静态列表收编为 IoC singleton）──
        binder.bind(SseHub.class).to(SseHub.class);

        // ── SSE event stream（连接表经 SseHub singleton）────────────────
        binder.contribute(Route.class).add(
            Route.get("/api/events/stream", EventsStreamHandler.class)
        );

        // Subscribe EventBus → broadcast (SSE + WebHook)
        binder.contribute(RuntimeHook.class).add(
            "app.events",
            new RuntimeHook() {
                @Override
                public void start(Container c) {
                    var hub = c.get(SseHub.class);
                    c.get(EventBus.class).subscribeEvent(NotificationEvent.class, event -> {
                        hub.broadcast(event.toSse());
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = NotificationFormatter.webhookText(event);
                        if (msg != null) c.get(WebhookClient.class).send(msg);
                    });
                }
            }
        // beforeIfPresent 而非 before：data.warmup 由 data 层（DataModule）拥有，本模块
        // 不携带它，而 1.5.6 起 before() 的未知 id 是启动期硬失败（Extension.validateOrdering），
        // 单独安装本模块的组合会直接起不来。分层引用一律用条件形式。
        ).beforeIfPresent("data.warmup");
    }

    /** GET /api/events/stream — SSE 事件流（连接注册/心跳经 SseHub）。 */
    public static final class EventsStreamHandler
            implements com.jujin.freeway.http.route.RouteHandler {
        private final SseHub hub;
        public EventsStreamHandler(@com.jujin.freeway.ioc.annotation.Inject SseHub hub) {
            this.hub = hub;
        }
        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            SseEmitter emitter = null;
            try {
                emitter = ctx.sse();
                hub.add(emitter);
                emitter.send("{\"type\":\"connected\"}");
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(15000);
                    emitter.send("{\"type\":\"heartbeat\"}");
                }
            } catch (Exception ignored) {
                // Client disconnected or server shutting down
            } finally {
                if (emitter != null) hub.remove(emitter);
            }
        }
    }
}
