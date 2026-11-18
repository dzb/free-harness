package com.jujin.harness.app;

import com.jujin.harness.market.NotificationEvent;
import com.jujin.harness.market.WebhookClient;
import com.jujin.harness.profile.ProfileHandlers;
import com.jujin.freeway.http.filter.ErrorMapper;

import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.event.EventBus;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks, config initialization.
 */
public final class AppModule implements ModuleEx {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AppModule.class);

    private static final String STARTED_AT = java.time.Instant.now().toString();
    private static final int PID = (int) ProcessHandle.current().pid();

    @Override
    public void bind(Binder binder) {
        // ── MetricsCollector ────────────────────────────────────
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);

        // ── SSE hub（审计 2026-11-19 F3：连接表从静态列表收编为 IoC singleton）──
        binder.bind(com.jujin.harness.app.web.SseHub.class).to(com.jujin.harness.app.web.SseHub.class);

        // FlowDriver 执行器仍在 DataModule（审计 2026-11-19 F4 实验：移到 AppModule 与
        // freeway 的内置 driver seed 冲突——Duplicate contribution id；只保留生命周期修复，
        // 归属迁移并入 Phase 2 结构收敛）。
        // ── User profile ─────────────────────────────────────
        binder.bind(com.jujin.harness.profile.UserProfileStore.class).to(com.jujin.harness.profile.UserProfileStore.class);
        binder.bind(com.jujin.harness.profile.ProfileGuidanceAgent.class).to(com.jujin.harness.profile.ProfileGuidanceAgent.class);
        binder.bind(com.jujin.harness.profile.StyleMatcher.class).to(com.jujin.harness.profile.StyleMatcher.class);
        binder.bind(com.jujin.harness.profile.StyleBasedStockPicker.class)
            .to(com.jujin.harness.profile.StyleBasedStockPicker.class);

        // ── Chat Agent v2 (LLM absence is answered 503 per-request via LlmReadiness) ────
        binder.bind(com.jujin.harness.chat.IntentClassifier.class).to(com.jujin.harness.chat.IntentClassifier.class);
        binder.bind(com.jujin.harness.chat.ChatSessionStore.class).to(com.jujin.harness.chat.ChatSessionStore.class);
        binder.bind(com.jujin.harness.chat.ChatAgent.class)
            .to(com.jujin.harness.chat.ChatAgent.class);
        binder.bind(com.jujin.harness.chat.SessionConsolidator.class)
            .to(com.jujin.harness.chat.SessionConsolidator.class);

        var routes = binder.contribute(Route.class);
        routes.add(Route.get("/api/profile", ProfileHandlers.GetProfile.class));
        routes.add(Route.put("/api/profile", ProfileHandlers.PutProfile.class));

        // ── Profile guidance endpoints ───────────────────────────
        routes.add(Route.post("/api/profile/guidance/start", ProfileHandlers.StartGuidance.class));
        routes.add(Route.post("/api/profile/guidance/answer", ProfileHandlers.AnswerGuidance.class));
        routes.add(Route.post("/api/profile/guidance/confirm", ProfileHandlers.ConfirmProfile.class));

        // ── Chat endpoints (per-request 503 via LlmReadiness when LLM not configured) ─────────
        routes.add(Route.post("/api/chat", com.jujin.harness.chat.handler.ChatHandlers.SendMessage.class));
        routes.add(Route.get("/api/chat/history", com.jujin.harness.chat.handler.ChatHandlers.GetHistory.class));
        routes.add(Route.get("/api/chat/stream", com.jujin.harness.chat.handler.ChatHandlers.ChatStream.class));
        routes.add(Route.delete("/api/chat/session", com.jujin.harness.chat.handler.ChatHandlers.ClearSession.class));
        // 多会话切换器 — 显式生命周期（getOrCreateSession 的"续聊"语义保持不变）
        routes.add(Route.post("/api/chat/session/new", com.jujin.harness.chat.handler.ChatHandlers.NewSession.class));
        routes.add(Route.post("/api/chat/session/switch", com.jujin.harness.chat.handler.ChatHandlers.SwitchSession.class));
        routes.add(Route.post("/api/chat/session/truncate", com.jujin.harness.chat.handler.ChatHandlers.TruncateSession.class));
        routes.add(Route.post("/api/chat/session/rename", com.jujin.harness.chat.handler.ChatHandlers.RenameSession.class));
        // HITL 审批决定 — 恢复挂起的 chat 工具循环
        routes.add(Route.post("/api/chat/hitl/respond", com.jujin.harness.chat.handler.ChatHandlers.RespondHitl.class));
        // chat 附件 — 上传（存 sessions/attachments/{userId}/），发送时随消息注入
        routes.add(Route.post("/api/chat/attachment", com.jujin.harness.chat.handler.ChatHandlers.UploadAttachment.class));

        // ── Metrics endpoint ─────────────────────────────────────
        routes.add(Route.get("/api/metrics", MetricsHandler.class));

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
                    // Eager-init so metric subscriptions exist from startup, not from
                    // the first /api/metrics visit (EventBus has no replay).
                    c.get(MetricsCollector.class);
                    var hub = c.get(com.jujin.harness.app.web.SseHub.class);
                    c.get(EventBus.class).subscribeEvent(NotificationEvent.class, event -> {
                        hub.broadcast(event.toSse());
                        // WebHook notification for diagnosis done / collect done / alerts
                        String msg = toNotify(event);
                        if (msg != null) c.get(WebhookClient.class).send(msg);
                    });
                }

                private String toNotify(NotificationEvent event) {
                    return switch (event) {
                        case NotificationEvent.DiagnosisDone d -> "诊股完成: " +
                            d.code() +
                            " " +
                            d.decision() +
                            " (" +
                            d.confidence() +
                            "%)";
                        case NotificationEvent.DiagnosisFailed f -> "诊股失败: " +
                            f.code() +
                            " — " +
                            f.error();
                        case NotificationEvent.DataCollectDone d -> "数据采集: " +
                            d.collected() +
                            " 条";
                        case NotificationEvent.DataCollectFailed f -> "采集失败: " +
                            f.error();
                        case NotificationEvent.FreshnessAlert a -> "数据新鲜度: " +
                            a.code() +
                            " 最新K线: " +
                            a.latestDate();
                        case NotificationEvent.PriceAlert a -> "价格预警: " +
                            a.name() +
                            "(" + a.code() + ") " +
                            a.direction() + " " +
                            a.targetPrice().toString();
                        default -> null;
                    };
                }
            }
        // beforeIfPresent 而非 before：data.warmup 由 data 层（DataModule）拥有，AppModule
        // 不携带它，而 1.5.6 起 before() 的未知 id 是启动期硬失败（Extension.validateOrdering），
        // 单独安装 AppModule 的组合会直接起不来。分层引用一律用条件形式。
        ).beforeIfPresent("data.warmup");

        // ── 统一错误处理：ErrorHandler（替代旧 ExceptionMapper）──
        // 响应只回固定文案，不泄漏内部异常消息（路径/DB/上游细节），详情进日志
        binder.contribute(ErrorMapper.class)
            .add(ErrorMapper.defaults())
            // Bad params (missing path var, invalid enum, …) → 400 with a fixed
            // body. Details go to the log only — never echo internals (R4).
            // 2.0.0 契约：mapper 只「映射」不写响应 —— 返回 ErrorResponse，服务器统一写出。
            .add(ex -> {
                if (ex instanceof IllegalArgumentException) {
                    LOG.warn("Bad request: {}", ex.toString());
                    return java.util.Optional.of(com.jujin.freeway.http.ErrorResponse.of(
                        com.jujin.freeway.http.HttpStatus.BAD_REQUEST, "bad_request", "bad request"));
                }
                return java.util.Optional.empty();
            })
            .add(ex -> {
                LOG.error("Unhandled error in HTTP handler", ex);
                return java.util.Optional.of(com.jujin.freeway.http.ErrorResponse.of(
                    com.jujin.freeway.http.HttpStatus.INTERNAL_ERROR,
                    "internal_error", "internal error"));
            });

        // ── Health checks (aggregated at /healthz by HealthFilter) ──
        // freeway 2.0.0 agentic API：运行时描述交付（绑定在 OpsModule——路由面在同处）
        binder.contribute(RuntimeHook.class).add("app.runtime.info", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) {
                c.get(RuntimeInfoService.class).attach(c);
            }
            @Override public void stop(com.jujin.freeway.ioc.Container c) { }
        });

        binder.contribute(HealthCheck.class).add("server", () -> {
            var rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024;
            long maxMb = rt.maxMemory() / 1024 / 1024;
            String detail = "startedAt=" + STARTED_AT + " pid=" + PID + " uptime="
                + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000 + "s"
                + " memory=" + usedMb + "/" + maxMb + "MB";
            // 审计 2026-11-18 P2-2：detail 此前拼好即弃（HealthResult.ok() 无参），
            // /healthz 看不到内存态势；内存 >90% 上限判 unhealthy。
            if (maxMb > 0 && usedMb > maxMb * 9 / 10) {
                return com.jujin.freeway.http.HealthResult.unhealthy(detail + " heap>90%");
            }
            return new com.jujin.freeway.http.HealthResult(true, detail);
        });

        // ── Static frontend ─────────────────────────────────
        // withSpaFallback（freeway 2.0.0）：history-mode 深链（/chat 等）在静态与
        // 路由链都未命中时回退本 mount 的 index.html；带扩展名的缺失仍 404，
        // 路由命中（/api/*）优先。取代 1.5.8 时代的 6 条手写深链路由。
        binder
            .contribute(StaticResourceMount.class)
            .add(
                StaticResourceMount.classpath("/", "/frontend")
                    .withRouteFallback(true)
                    .withSpaFallback(true)
            );
    }

    /** GET /api/events/stream — SSE 事件流（连接注册/心跳经 SseHub）。 */
    public static final class EventsStreamHandler
            implements com.jujin.freeway.http.route.RouteHandler {
        private final com.jujin.harness.app.web.SseHub hub;
        public EventsStreamHandler(@com.jujin.freeway.ioc.annotation.Inject
                                   com.jujin.harness.app.web.SseHub hub) {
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
