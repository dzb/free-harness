package com.jujin.harness.analysis.handler;

import com.jujin.harness.analysis.DiagnosisInFlight;
import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.store.DiagnosisStoreV2;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.Map;
import static com.jujin.harness.analysis.handler.Serialization.Serialize.decode;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * Batch diagnosis and rerun routes.
 */
public final class DiagnosisHandlers {

    private DiagnosisHandlers() {}

    public static final class BatchDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final AccountStore accounts;
        private final LlmReadiness llm;
        private final DiagnosisStoreV2 store;
        public BatchDiagnose(@Inject AnalyseGraph graph, @Inject AccountStore accounts,
                             @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.accounts = accounts; this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            Market m = Market.parse(pathVar(ctx, "market"));
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var acct = accounts.account(account);
            String accountStyle = acct != null ? acct.investStyle() : graph.defaultStyleId();
            var stocks = accounts.watchlist(account);
            String mode = PipelineContract.normalizeMode(queryParam(ctx, "mode"));
            // 审计 2026-09：batch 从不查当日缓存 — 重复点击整榜全价重跑。默认跳过今日
            // 已有（同账户风格）结果的代码，force=1 显式全量重跑。
            boolean force = "1".equals(queryParam(ctx, "force"));
            String styleId = accountStyle;
            var results = new ArrayList<Map<String, Object>>();
            int skipped = 0;
            for (String code : stocks) {
                if (!force && store.existsToday(code, m, styleId)) { skipped++; continue; }
                try {
                    var r = PipelineContract.MODE_LIGHT.equals(mode)
                        ? graph.diagnoseLight(code, m, null, accountStyle, account)
                        : graph.diagnose(code, m, null, accountStyle, account);
                    store.save(r, m, accountStyle);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    results.add(Map.of("code", code, "error", errorMessage(e)));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", results.size(),
                "skippedCached", skipped, "results", results));
        }
    }

    public static final class ReRun implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final LlmReadiness llm;
        public ReRun(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String code = decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            code = com.jujin.harness.market.TickerNormalizer.normalize(code, market);
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码")); return;
            }
            String mode = PipelineContract.normalizeMode(queryParam(ctx, "mode"));
            String flight = DiagnosisInFlight.key(market.name(), code,
                graph.defaultStyleId(), mode);
            if (!DiagnosisInFlight.begin(flight)) {
                ctx.sendJson(409, Map.of("error", "该股票的重跑已在执行中")); return;
            }
            try {
                var result = PipelineContract.MODE_LIGHT.equals(mode)
                    ? graph.diagnoseLight(code, market) : graph.diagnose(code, market);
                store.save(result, market, graph.defaultStyleId());
                ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                    "confidence", result.confidence(), "position", result.position()));
            } finally {
                DiagnosisInFlight.end(flight);
            }
        }
    }

    public static final class Dag implements RouteHandler {
        private final AnalyseGraph graph;
        private final LlmReadiness llm;
        public Dag(@Inject AnalyseGraph graph, @Inject LlmReadiness llm) { this.llm = llm; this.graph = graph; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            var g = graph.buildGraph();
            String puml = g.toPlantUml();
            ctx.setHeader("Content-Type", "text/plain;charset=utf-8");
            ctx.sendText(200, puml);
        }
    }

}
