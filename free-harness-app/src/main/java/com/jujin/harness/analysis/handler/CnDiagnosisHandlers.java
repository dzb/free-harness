package com.jujin.harness.analysis.handler;

import com.jujin.harness.analysis.DiagnosisInFlight;
import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.ClientGoneException;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.harness.diagnosis.DiagnosisFreshness;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.store.DiagnosisStoreV2;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.FinDataStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * CN diagnosis routes.
 */
public final class CnDiagnosisHandlers {

    private CnDiagnosisHandlers() {}

    public static final class Diagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final DiagnosisFreshness freshness;
        private final FinDataStore finDataStore;
        private final LlmReadiness llm;
        public Diagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store,
                        @Inject DiagnosisFreshness freshness,
                        @Inject FinDataStore finDataStore, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store; this.freshness = freshness;
            this.finDataStore = finDataStore;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            // 审计修复 2026-09：mode/style 一律规范化 — mode 入指纹（防 light 结果喂 full 请求），
            // style 收敛 canonical id（防原始 query 值穿进存储文件名）。
            String mode = PipelineContract.normalizeMode(queryParam(ctx, "mode"));
            String code = Serialization.Serialize.decode(pathVar(ctx, "code"));
            code = com.jujin.harness.market.TickerNormalizer.normalize(code, Market.CN);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码")); return;
            }
            InvestStyleProfile style = InvestStyleProfile.of(queryParam(ctx, "investStyle"));
            String styleId = style.id();

            // Check cache
            String dagJson = graph.getDagJson();
            if (dagJson != null) {
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style, mode, dagJson,
                    graph.debateRounds(), graph.riskRounds());
                if (fp.isPresent()) {
                    Optional<Map<String, Object>> cached = store.findCached(code, Market.CN, styleId, fp.get());
                    if (cached.isPresent()) {
                        ctx.sendJson(200, cached.get());
                        return;
                    }
                }
            }

            String flight = DiagnosisInFlight.key("CN", code, styleId, mode);
            if (!DiagnosisInFlight.begin(flight)) {
                ctx.sendJson(409, Map.of("error", "同代码/风格/模式的诊断正在执行中，未重复触发"));
                return;
            }
            try {
                // 账户上下文随诊断 run 下传——长期记忆按账户召回（P1-10）
                String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
                var result = PipelineContract.MODE_LIGHT.equals(mode)
                    ? graph.diagnoseLight(code, Market.CN, null, styleId, account)
                    : graph.diagnose(code, Market.CN, null, styleId, account);
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style, mode,
                    graph.getDagJson(), graph.debateRounds(), graph.riskRounds());
                store.save(result, Market.CN, styleId, fp.orElse(null));
                ctx.sendJson(200, result);
            } finally {
                DiagnosisInFlight.end(flight);
            }
        }

    }

    public static final class DiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final DiagnosisFreshness freshness;
        private final LlmReadiness llm;
        public DiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store,
                              @Inject DiagnosisFreshness freshness, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store; this.freshness = freshness;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String mode = PipelineContract.normalizeMode(queryParam(ctx, "mode"));
            String code = Serialization.Serialize.decode(pathVar(ctx, "code"));
            code = com.jujin.harness.market.TickerNormalizer.normalize(code, Market.CN);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码")); return;
            }

            // ── Check for cached same-day result (before opening SSE) ──
            InvestStyleProfile style = InvestStyleProfile.of(queryParam(ctx, "investStyle"));
            String styleId = style.id();
            String dagJson = graph.getDagJson();
            if (dagJson != null) {
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style, mode, dagJson,
                    graph.debateRounds(), graph.riskRounds());
                if (fp.isPresent()) {
                    Optional<Map<String, Object>> cached = store.findCached(
                        code, Market.CN, styleId, fp.get());
                    if (cached.isPresent()) {
                        // EventSource 规范要求 text/event-stream — 缓存命中若回 application/json，
                        // 浏览器判 fatal error，前端永远"连接中断"看不到已有结果（审计 A3）。
                        // 缓存条目按 result 事件形状经 SSE 下发。
                        try (SseEmitter em = ctx.sse()) {
                            em.send(JsonUtils.toJson(cachedAsResultEvent(cached.get())));
                        }
                        return;
                    }
                }
            }

            try (SseEmitter emitter = ctx.sse()) {
                // ── Full diagnosis with SSE streaming ──
                // Keep-alive heartbeat — prevents browser timeout during long LLM calls
                var heartbeat = Executors.newSingleThreadScheduledExecutor();
                heartbeat.scheduleAtFixedRate(() -> {
                    synchronized (emitter) {
                        try { emitter.send(": heartbeat\n\n"); } catch (Exception ignored) { heartbeat.shutdown(); }
                    }
                }, 15, 15, TimeUnit.SECONDS);
                DiagnosisEvent.Listener listener = event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.toJson(Serialization.Serialize.eventMap(event))); }
                catch (Exception disconnected) {
                    // 断连不再被吞 — 抛出信号让拦截器 ctx.stop()，停止继续烧 token（审计 F-27）
                    throw new ClientGoneException(disconnected);
                }
                    }
                };
                String flight = DiagnosisInFlight.key("CN", code, styleId, mode);
                if (!DiagnosisInFlight.begin(flight)) {
                    heartbeat.shutdown();
                    emitter.close();
                    return;
                }
                DiagnosisResult result;
                try {
                    // 账户上下文随诊断 run 下传——长期记忆按账户召回（P1-10）
                    String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
                    // 附件上下文（深度诊断）：stash 单次取回，随 run 注入管线
                    String attachText = com.jujin.harness.diagnosis.DiagnosisAttachmentStash
                        .take(queryParam(ctx, "attachKey"));
                    if (PipelineContract.MODE_LIGHT.equals(mode)) result = graph.diagnoseLight(code, Market.CN, listener, styleId, account, attachText);
                    else result = graph.diagnose(code, Market.CN, listener, styleId, account, attachText);
                } finally {
                    DiagnosisInFlight.end(flight);
                    heartbeat.shutdown();
                }
                // Save with fingerprint for future cache hits
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style, mode,
                    graph.getDagJson(), graph.debateRounds(), graph.riskRounds());
                store.save(result, Market.CN, styleId, fp.orElse(null));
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
        return Serialization.Serialize.eventMap(ev);
    }

    /**
     * 获取最新诊断报告（当日）
     * GET /api/analysis/{code}/latest?style=value
     */
    public static final class GetLatestDiagnosis implements RouteHandler {
        private final DiagnosisStoreV2 diagnosisStore;

        public GetLatestDiagnosis(@Inject DiagnosisStoreV2 diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String code = Serialization.Serialize.decode(pathVar(ctx, "code"));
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
        private final DiagnosisStoreV2 diagnosisStore;

        public GetDiagnosisHistory(@Inject DiagnosisStoreV2 diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String code = Serialization.Serialize.decode(pathVar(ctx, "code"));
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
        private final DiagnosisStoreV2 diagnosisStore;

        private final LlmReadiness llm;
        public BatchDiagnosisStatus(@Inject DiagnosisStoreV2 diagnosisStore, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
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
