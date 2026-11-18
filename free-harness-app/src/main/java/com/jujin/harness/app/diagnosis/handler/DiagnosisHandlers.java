package com.jujin.harness.app.diagnosis.handler;
import static com.jujin.harness.app.web.ResponseMapper.decode;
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

    public static final class Diagnose implements RouteHandler {
        private final DiagnosisGraph graph;
        private final FundamentalsStore finDataStore;
        private final LlmReadiness llm;
        private final DiagnosisRunService runService;
        private final com.jujin.harness.diagnosis.PmLoopDiagnosis pmLoop;
        public Diagnose(@Inject DiagnosisGraph graph,
                        @Inject FundamentalsStore finDataStore, @Inject LlmReadiness llm,
                        @Inject DiagnosisRunService runService,
                        @Inject com.jujin.harness.diagnosis.PmLoopDiagnosis pmLoop) {
            this.llm = llm;
            this.graph = graph; this.finDataStore = finDataStore;
            this.runService = runService; this.pmLoop = pmLoop;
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
            String code = ResponseMapper.decode(pathVar(ctx, "code"));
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
        private final com.jujin.harness.diagnosis.PmLoopDiagnosis pmLoop;
        private final JsonlDiagnosisStore store;
        public DiagnoseStream(@Inject LlmReadiness llm,
                              @Inject DiagnosisRunService runService,
                              @Inject com.jujin.harness.diagnosis.PmLoopDiagnosis pmLoop,
                              @Inject JsonlDiagnosisStore store) {
            this.llm = llm;
            this.runService = runService; this.pmLoop = pmLoop; this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            // mode=quick|pm → PM 编排（token 约 DAG 的 1/5，日常诊断默认）；
            // 其余（缺省/light/full）→ DAG（可复现，回测/批量/正式账本）
            String rawMode = queryParam(ctx, "mode");
            boolean quick = "quick".equalsIgnoreCase(rawMode) || "pm".equalsIgnoreCase(rawMode);
            String mode = quick ? "pm-loop" : PipelineContract.normalizeMode(rawMode);
            String code = ResponseMapper.decode(pathVar(ctx, "code"));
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
     * 获取最新诊断报告（当日）
     * GET /api/analysis/{code}/latest?style=value
     */
    public static final class GetLatestDiagnosis implements RouteHandler {
        private final JsonlDiagnosisStore diagnosisStore;

        public GetLatestDiagnosis(@Inject JsonlDiagnosisStore diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String code = ResponseMapper.decode(pathVar(ctx, "code"));
            String style = queryParam(ctx, "style", "value");

            Optional<Map<String, Object>> diagnosis =
                diagnosisStore.loadLatest(code, Market.CN, style);

            if (diagnosis.isEmpty()) {
                ctx.sendJson(404, Map.of(
                    "error", "未找到诊断报告",
                    "code", code,
                    "style", style
                ));
                return;
            }

            ctx.sendJson(200, diagnosis.get());
        }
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
            String code = ResponseMapper.decode(pathVar(ctx, "code"));
            String style = queryParam(ctx, "style", "value");
            String limitStr = queryParam(ctx, "limit", "10");
            int limit = Integer.parseInt(limitStr);

            List<Map<String, Object>> history =
                diagnosisStore.loadRecent(code, Market.CN, style, limit);

            ctx.sendJson(200, Map.of(
                "code", code,
                "style", style,
                "total", history.size(),
                "history", history
            ));
        }
    }

    /**
     * 批量查询诊断状态
     * POST /api/analysis/batch/status
     * Body: {"codes": ["600519", "000858"], "style": "value"}
     */
    public static final class BatchDiagnosisStatus implements RouteHandler {
        private final JsonlDiagnosisStore diagnosisStore;

        private final LlmReadiness llm;
        public BatchDiagnosisStatus(@Inject JsonlDiagnosisStore diagnosisStore, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            @SuppressWarnings("unchecked")
            List<String> codes = (List<String>) body.get("codes");
            if (codes == null || codes.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "body.codes 必填且非空")); return;
            }
            String style = (String) body.getOrDefault("style", "value");

            Map<String, Boolean> status = new LinkedHashMap<>();
            for (String code : codes) {
                boolean exists = diagnosisStore.existsToday(code, Market.CN, style);
                status.put(code, exists);
            }

            ctx.sendJson(200, Map.of(
                "style", style,
                "status", status
            ));
        }
    }
}
