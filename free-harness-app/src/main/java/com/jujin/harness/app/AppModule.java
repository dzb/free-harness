package com.jujin.harness.app;

import com.jujin.harness.market.AgentEvent;
import com.jujin.harness.market.WebhookClient;
import com.jujin.harness.profile.ProfileGuidanceAgent;
import com.jujin.harness.profile.ProfileHandlers;
import com.jujin.freeway.http.filter.ErrorMapper;

import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.event.EventBus;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Application facade module — cross-cutting concerns visible at the top level:
 * SSE event bridge, static file serving, global health checks, config initialization.
 */
public final class AppModule implements ModuleEx {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AppModule.class);

    private static final List<SseEmitter> CONNECTED =
        new CopyOnWriteArrayList<>();
    private static final String STARTED_AT = java.time.Instant.now().toString();
    private static final int PID = (int) ProcessHandle.current().pid();

    @Override
    public void bind(Binder binder) {
        // ── MetricsCollector ────────────────────────────────────
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);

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
        routes.add(Route.delete("/api/chat/session", com.jujin.harness.chat.handler.ChatHandlers.ClearSession.class));
        // HITL 审批决定 — 恢复挂起的 chat 工具循环
        routes.add(Route.post("/api/chat/hitl/respond", com.jujin.harness.chat.handler.ChatHandlers.RespondHitl.class));

        // ── Metrics endpoint ─────────────────────────────────────
        routes.add(Route.get("/api/metrics", MetricsHandler.class));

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
                    // Eager-init so metric subscriptions exist from startup, not from
                    // the first /api/metrics visit (EventBus has no replay).
                    c.get(MetricsCollector.class);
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
                        if (msg != null) c.get(WebhookClient.class).send(msg);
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
        binder.contribute(HealthCheck.class).add("server", () -> {
            var rt = Runtime.getRuntime();
            String detail = "startedAt=" + STARTED_AT + " pid=" + PID + " uptime="
                + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000 + "s"
                + " memory=" + (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024
                + "/" + rt.maxMemory() / 1024 / 1024 + "MB";
            return com.jujin.freeway.http.HealthResult.ok();
        });

        // ── Static frontend (SPA fallthrough) ───────────────
        binder
            .contribute(StaticResourceMount.class)
            .add(
                StaticResourceMount.classpath("/", "/frontend").withFallthrough(true)
            );

        // ── SPA 深链显式路由（前端 agent 化 E2E 实测抓出）──────────
        // StaticResourceMount 的 fallthrough 只把未命中让给路由链，无 index 回退——
        // history-mode 深链（/chat 等）404 JSON，SPA 前端在 fat-jar 部署下从未真正可导航。
        // freeway 1.5.8 已备 withSpaIndex（freeway be67d4ee），发布后可换框架方案删此段。
        var spaHandler = new com.jujin.freeway.http.route.RouteHandler() {
            @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
                try (var in = getClass().getResourceAsStream("/frontend/index.html")) {
                    if (in == null) { ctx.sendJson(404, Map.of("error", "frontend not packaged")); return; }
                    ctx.setHeader("Content-Type", "text/html;charset=utf-8");
                    ctx.setHeader("Cache-Control", "no-cache");
                    ctx.text(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
        };
        for (var deep : List.of("/chat", "/backtest", "/batch", "/sector", "/settings", "/agent")) {
            binder.contribute(com.jujin.freeway.http.route.Route.class)
                .add(com.jujin.freeway.http.route.Route.get(deep, spaHandler));
        }
    }
}
