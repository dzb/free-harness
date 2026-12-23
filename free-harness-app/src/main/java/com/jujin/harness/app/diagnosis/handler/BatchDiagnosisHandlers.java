package com.jujin.harness.app.diagnosis.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.app.diagnosis.AnalysisEvidenceService;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.Map;

/**
 * Batch diagnosis and rerun routes.
 */
public final class BatchDiagnosisHandlers {

    private BatchDiagnosisHandlers() {}

    public static final class BatchDiagnose implements RouteHandler {
        private final DiagnosisGraph graph;
        private final AccountStore accounts;
        private final LlmReadiness llm;
        private final JsonlDiagnosisStore store;
        private final AnalysisEvidenceService evidence;
        public BatchDiagnose(@Inject DiagnosisGraph graph, @Inject AccountStore accounts,
                             @Inject JsonlDiagnosisStore store, @Inject LlmReadiness llm,
                             @Inject AnalysisEvidenceService evidence) {
            this.llm = llm;
            this.graph = graph; this.accounts = accounts; this.store = store;
            this.evidence = evidence;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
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
                    AnalysisEvidencePack pack = evidence.buildSafe(code, m, accountStyle);
                    var r = PipelineContract.MODE_LIGHT.equals(mode)
                        ? graph.diagnoseLight(code, m, null, accountStyle, account, null, pack)
                        : graph.diagnose(code, m, null, accountStyle, account, null, pack);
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
    }    public static final class Dag implements RouteHandler {
        private final DiagnosisGraph graph;
        private final LlmReadiness llm;
        public Dag(@Inject DiagnosisGraph graph, @Inject LlmReadiness llm) { this.llm = llm; this.graph = graph; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            var g = graph.buildGraph();
            String puml = g.toPlantUml();
            ctx.setHeader("Content-Type", "text/plain;charset=utf-8");
            ctx.sendText(200, puml);
        }
    }

}
