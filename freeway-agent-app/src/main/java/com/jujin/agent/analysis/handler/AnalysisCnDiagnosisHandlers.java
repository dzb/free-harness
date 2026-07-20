package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * CN diagnosis routes.
 */
public final class AnalysisCnDiagnosisHandlers {

    private AnalysisCnDiagnosisHandlers() {}

    public static final class Diagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final DiagnosisFreshness freshness;
        private final FinDataStore finDataStore;
        public Diagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store,
                        @Inject DiagnosisFreshness freshness,
                        @Inject FinDataStore finDataStore) {
            this.graph = graph; this.store = store; this.freshness = freshness;
            this.finDataStore = finDataStore;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String mode = queryParam(ctx, "mode");
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            String investStyle = queryParam(ctx, "investStyle");
            InvestStyleProfile style = InvestStyleProfile.of(investStyle);

            // Check cache
            String dagJson = graph.getDagJson();
            if (dagJson != null) {
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style, dagJson,
                    graph.debateRounds(), graph.riskRounds());
                if (fp.isPresent()) {
                    Optional<Map<String, Object>> cached = store.findCached(code, Market.CN, investStyle, fp.get());
                    if (cached.isPresent()) {
                        ctx.sendJson(200, cached.get());
                        return;
                    }
                }
            }

            var result = "light".equals(mode) ? graph.diagnoseLight(code, Market.CN, null, investStyle)
                : graph.diagnose(code, Market.CN, null, investStyle);
            Optional<String> fp = freshness.fingerprint(code, Market.CN, style,
                graph.getDagJson(), graph.debateRounds(), graph.riskRounds());
            store.save(result, Market.CN, investStyle, fp.orElse(null));
            ctx.sendJson(200, result);
        }

        private List<String> computeQualityFlags(String code) {
            var flags = new ArrayList<String>();
            try {
                var lines = finDataStore.queryHistory(code, java.time.LocalDate.now(), 90, 1);
                if (lines.isEmpty()) return flags;
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(lines.get(0));
                double eps  = dbl(o, "eps"), ocfs = dbl(o, "opCashFlowPerShare");
                double roe  = dbl(o, "roe"), ta = dbl(o, "totalAssets"), te = dbl(o, "totalEquity");
                double npy  = dbl(o, "netProfitYoy");
                if (roe <= 0) flags.add("ROE为负 — 公司不盈利");
                if (eps > 0 && ocfs != 0 && ocfs/eps < 0.3) flags.add("现金利润比<30% — 利润质量存疑");
                if (ta > 0 && te > 0 && ta/te > 5) flags.add("权益乘数>5x — 高杠杆风险");
                if (npy < -20) flags.add("净利增速<-20% — 业绩加速恶化");
            } catch (Exception ignored) {}
            return flags;
        }
        private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
            Object v = o.get(k); if (v == null) return 0;
            try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
        }
    }

    public static final class DiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final DiagnosisFreshness freshness;
        public DiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store,
                              @Inject DiagnosisFreshness freshness) {
            this.graph = graph; this.store = store; this.freshness = freshness;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String mode = queryParam(ctx, "mode");
            String investStyle = queryParam(ctx, "investStyle");
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));

            // ── Check for cached same-day result (before opening SSE) ──
            InvestStyleProfile style = InvestStyleProfile.of(investStyle);
            String dagJson = graph.getDagJson();
            if (dagJson != null) {
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style, dagJson,
                    graph.debateRounds(), graph.riskRounds());
                if (fp.isPresent()) {
                    Optional<Map<String, Object>> cached = store.findCached(
                        code, Market.CN, investStyle, fp.get());
                    if (cached.isPresent()) {
                        ctx.sendJson(200, cached.get());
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
                        try { emitter.send(JsonUtils.stringify(AnalysisSerialization.Serialize.eventMap(event))); } catch (Exception ignored) {}
                    }
                };
                DiagnosisResult result;
                if ("light".equals(mode)) result = graph.diagnoseLight(code, Market.CN, listener, investStyle);
                else result = graph.diagnose(code, Market.CN, listener, investStyle);
                // Save with fingerprint for future cache hits
                Optional<String> fp = freshness.fingerprint(code, Market.CN, style,
                    graph.getDagJson(), graph.debateRounds(), graph.riskRounds());
                store.save(result, Market.CN, investStyle, fp.orElse(null));
                heartbeat.shutdown();
            }
        }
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
        public void handle(HttpContext ctx) throws Exception {
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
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
        public void handle(HttpContext ctx) throws Exception {
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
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

        public BatchDiagnosisStatus(@Inject DiagnosisStoreV2 diagnosisStore) {
            this.diagnosisStore = diagnosisStore;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            @SuppressWarnings("unchecked")
            List<String> codes = (List<String>) body.get("codes");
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
