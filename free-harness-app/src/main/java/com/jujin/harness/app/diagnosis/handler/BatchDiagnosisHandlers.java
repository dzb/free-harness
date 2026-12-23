package com.jujin.harness.app.diagnosis.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.app.diagnosis.DiagnosisTodayPolicy;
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
        private final DiagnosisRunService runs;
        private final AccountStore accounts;
        private final LlmReadiness llm;
        private final JsonlDiagnosisStore store;
        public BatchDiagnose(@Inject DiagnosisRunService runs, @Inject AccountStore accounts,
                             @Inject JsonlDiagnosisStore store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.runs = runs; this.accounts = accounts; this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            Market m = Market.parse(pathVar(ctx, "market"));
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var acct = accounts.account(account);
            String accountStyle = acct != null ? acct.investStyle() : runs.defaultStyleId();
            var stocks = accounts.watchlist(account);
            String mode = DiagnosisRunService.canonicalMode(queryParam(ctx, "mode"));
            boolean force = "1".equals(queryParam(ctx, "force"));
            var doneToday = DiagnosisTodayPolicy.todayDoneOf(store);
            var results = new ArrayList<Map<String, Object>>();
            int skipped = 0;
            for (String code : stocks) {
                if (!force && doneToday.test(code, mode)) { skipped++; continue; }
                try {
                    var outcome = runs.runFresh(new DiagnosisRunService.Request(
                        m, code, InvestStyleProfile.of(accountStyle), mode, account,
                        null, null, false));
                    var r = outcome.result();
                    if (r == null) {
                        results.add(Map.of("code", code, "error", "诊断未返回结果"));
                        continue;
                    }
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
    public static final class Dag implements RouteHandler {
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
