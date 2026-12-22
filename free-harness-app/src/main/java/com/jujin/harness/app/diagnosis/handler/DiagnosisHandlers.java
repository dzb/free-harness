package com.jujin.harness.app.diagnosis.handler;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.app.web.ResponseMapper;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.ClientGoneException;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.*;

/**
 * CN diagnosis routes.
 */
public final class DiagnosisHandlers {

    private DiagnosisHandlers() {}

    /** POST /api/analysis/{code}/cancel — 取消该代码在途诊断（可选 ?mode=light|full|quick）。 */
    public static final class CancelDiagnosis implements RouteHandler {
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = com.jujin.harness.market.TickerNormalizer.normalize(
                pathVar(ctx, "code"), Market.CN);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码"));
                return;
            }
            String rawMode = queryParam(ctx, "mode");
            String mode = rawMode == null || rawMode.isBlank() ? null : rawMode.strip().toLowerCase();
            if (mode != null && !List.of("quick", "light", "full", "pm-loop").contains(mode)) {
                ctx.sendJson(400, Map.of("error", "mode 只能是 quick|light|full"));
                return;
            }
            var cancelled = com.jujin.harness.diagnosis.DiagnosisProgressRegistry
                .cancelForCode(code, mode);
            if (cancelled.isEmpty()) {
                ctx.sendJson(200, Map.of("state", "not_running", "code", code));
                return;
            }
            var ids = new ArrayList<String>();
            for (var r : cancelled) ids.add(r.runId());
            ctx.sendJson(202, Map.of("state", "cancelling", "code", code, "runIds", ids));
        }
    }

    /** GET /api/analysis/{code}/progress — 诊断任务进度快照（只读；最近 3 个 run）。 */
    public static final class GetDiagnosisProgress implements RouteHandler {
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = com.jujin.harness.market.TickerNormalizer.normalize(
                pathVar(ctx, "code"), Market.CN);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码"));
                return;
            }
            var runs = com.jujin.harness.diagnosis.DiagnosisProgressRegistry.runsForCode(code);
            var list = new ArrayList<Map<String, Object>>();
            boolean active = false;
            for (int i = 0; i < runs.size() && i < 3; i++) {
                var r = runs.get(i);
                if (r.active()) active = true;
                list.add(r.snapshot());
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("code", code);
            m.put("active", active);
            m.put("runs", list);
            ctx.sendJson(200, m);
        }
    }

    public static final class Diagnose implements RouteHandler {
        private final DiagnosisGraph graph;
        private final FundamentalsStore finDataStore;
        private final LlmReadiness llm;
        private final DiagnosisRunService runService;
        public Diagnose(@Inject DiagnosisGraph graph,
                        @Inject FundamentalsStore finDataStore, @Inject LlmReadiness llm,
                        @Inject DiagnosisRunService runService) {
            this.llm = llm;
            this.graph = graph; this.finDataStore = finDataStore;
            this.runService = runService;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            // 审计修复 2026-09：mode/style 一律规范化 — mode 入指纹（防 light 结果喂 full 请求），
            // style 收敛 canonical id（防原始 query 值穿进存储文件名）。
            // 审计 2026-11-18 P2-1：quick|pm → PM 编排——与非流式/stream 两个入口语义
            // 对齐（此前非流式把 quick 归一成 full，同一资源两入口跑出不同深度）。
            String rawMode = queryParam(ctx, "mode");
            String mode = ("quick".equalsIgnoreCase(rawMode) || "pm".equalsIgnoreCase(rawMode))
                ? "pm-loop" : PipelineContract.normalizeMode(rawMode);
            String code = pathVar(ctx, "code");
            code = com.jujin.harness.market.TickerNormalizer.normalize(code, Market.CN);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码")); return;
            }
            InvestStyleProfile style = InvestStyleProfile.of(queryParam(ctx, "investStyle"));
            String styleId = style.id();

            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            try {
                var out = runService.run(new DiagnosisRunService.Request(Market.CN, code, style,
                    mode, account, null, null, true));
                ctx.sendJson(200, out.isCached() ? out.cached().get() : out.result());
            } catch (DiagnosisRunService.InFlightException e) {
                ctx.sendJson(409, Map.of("error", e.getMessage()));
            }
        }

    }

    public static final class DiagnoseStream implements RouteHandler {
        private final LlmReadiness llm;
        private final DiagnosisRunService runService;
        public DiagnoseStream(@Inject LlmReadiness llm,
                              @Inject DiagnosisRunService runService) {
            this.llm = llm;
            this.runService = runService;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            // mode=quick|pm → PM 编排（token 约 DAG 的 1/5，日常诊断默认）；
            // 其余（缺省/light/full）→ DAG（可复现，回测/批量/正式账本）
            String rawMode = queryParam(ctx, "mode");
            boolean quick = "quick".equalsIgnoreCase(rawMode) || "pm".equalsIgnoreCase(rawMode);
            String mode = quick ? "pm-loop" : PipelineContract.normalizeMode(rawMode);
            String code = pathVar(ctx, "code");
            code = com.jujin.harness.market.TickerNormalizer.normalize(code, Market.CN);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码")); return;
            }

            InvestStyleProfile style = InvestStyleProfile.of(queryParam(ctx, "investStyle"));
            String styleId = style.id();
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            String attachText = com.jujin.harness.diagnosis.DiagnosisAttachmentStash
                .take(queryParam(ctx, "attachKey"));

            // ── 缓存命中（必须在开 SSE 之前判定）──
            var cacheProbe = new DiagnosisRunService.Request(Market.CN, code, style, mode,
                account, null, attachText, true);
            var hit = runService.findCached(cacheProbe, styleId);
            if (hit.isPresent()) {
                // EventSource 规范要求 text/event-stream — 缓存命中若回 application/json，
                // 浏览器判 fatal error，前端永远"连接中断"看不到已有结果（审计 A3）。
                try (SseEmitter em = ctx.sse()) {
                    em.send(JsonUtils.toJson(cachedAsResultEvent(hit.get())));
                }
                return;
            }

            try (SseEmitter emitter = ctx.sse()) {
                // ── Full diagnosis with SSE streaming ──
                // Keep-alive heartbeat — prevents browser timeout during long LLM calls
                var heartbeat = HandlerSupport.startHeartbeat(emitter, HandlerSupport.HEARTBEAT_SECONDS);
                DiagnosisEvent.Listener listener = event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.toJson(ResponseMapper.eventMap(event))); }
                catch (Exception disconnected) {
                    // 断连不再被吞 — 抛出信号让拦截器 ctx.stop()，停止继续烧 token（审计 F-27）
                    throw new ClientGoneException(disconnected);
                }
                    }
                };
                try {
                    if (quick) {
                        // PM 编排路径：一次工具循环（token 约 DAG 的 1/5）。
                        // 2026-11-17 收口：执行/防重/账本统一走 DiagnosisRunService
                        // （此前 handler 直调 pmLoop 并自行 store.save——chat 路径同样
                        // 直调却完全不落账本，两条 quick 路径行为分叉）。
                        // toolObserver：工具调用实时进 SSE（前端诊断面板显示"正在查什么"）。
                        var outcome = runService.run(new DiagnosisRunService.Request(Market.CN, code, style, "pm-loop",
                            account, listener, attachText, false,
                            use -> listener.onEvent(new DiagnosisEvent("tool", "running",
                                use.tool(), use.argsSummary() != null ? use.argsSummary() : "",
                                0, java.util.Map.of("elapsedMs", String.valueOf(use.elapsedMs()))))));
                        // result 事件发射在 handler（PmLoopDiagnosis 内部只发 done）——
                        // 收口时曾误删，导致 quick SSE 无 result（TUI/面板空白）
                        listener.onEvent(DiagnosisEvent.result(outcome.result()));
                    } else {
                        runService.run(new DiagnosisRunService.Request(Market.CN, code, style, mode,
                            account, listener, attachText, false));
                    }
                } catch (DiagnosisRunService.InFlightException e) {
                    heartbeat.shutdown();
                    // 旧实现静默 close() → 客户端收到空 200（表现为"连接中断"）。
                    // 发一条 error 事件让前端明确告知"另一诊断在跑"。
                    synchronized (emitter) {
                        try {
                            emitter.send(JsonUtils.toJson(Map.of(
                                "node", "", "status", "error", "label", "已在执行中",
                                "message", e.getMessage(), "progress", 0)));
                        } catch (Exception ignored) { }
                    }
                    emitter.close();
                } finally {
                    heartbeat.shutdown();
                }
            }
        }
    }

    /** 存储条目 → SSE result 事件（extra 键与 DiagnosisEvent.result 对齐）。 */
    private static Map<String, Object> cachedAsResultEvent(Map<String, Object> entry) {
        var extra = new LinkedHashMap<String, String>();
        for (var e : entry.entrySet()) {
            if (e.getValue() != null) extra.put(e.getKey(), String.valueOf(e.getValue()));
        }
        extra.put("ticker", String.valueOf(entry.get("code")));
        extra.put("tickerName", String.valueOf(entry.get("name")));
        if (entry.get("analystReports") != null) {
            extra.put("analystReportsJson", String.valueOf(entry.get("analystReports")));
        }
        var ev = new DiagnosisEvent("", "result", "缓存命中",
            entry.getOrDefault("decision", "") + " " + entry.getOrDefault("confidence", "") + "%",
            100, Collections.unmodifiableMap(extra));
        return ResponseMapper.eventMap(ev);
    }

    /**
     * 查询历史诊断记录
     * GET /api/analysis/{code}/history?style=value&limit=10
     */
    public static final class GetDiagnosisHistory implements RouteHandler {
        private final JsonlDiagnosisStore diagnosisStore;

        public GetDiagnosisHistory(@Inject JsonlDiagnosisStore diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            String style = queryParam(ctx, "style", "value");
            String limitStr = queryParam(ctx, "limit", "10");
            int limit = Integer.parseInt(limitStr);
            // 审计 2026-11-18-R2 A2：默认只返回正式 DAG 条目——quick（pm-loop）落账
            // 但不冒充正式记录。?scope=all 才返回全部，响应保留 orchestration 供 UI 标记。
            boolean all = "all".equalsIgnoreCase(queryParam(ctx, "scope", "formal"));
            var scope = all
                ? JsonlDiagnosisStore.DiagnosisScope.ALL
                : JsonlDiagnosisStore.DiagnosisScope.FORMAL;

            List<Map<String, Object>> history =
                diagnosisStore.loadRecent(code, Market.CN, style, limit, scope);

            ctx.sendJson(200, Map.of(
                "code", code,
                "style", style,
                "scope", all ? "all" : "formal",
                "total", history.size(),
                "history", history
            ));
        }
    }
}
