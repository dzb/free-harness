package com.jujin.harness.app.diagnosis.handler;
import static com.jujin.harness.app.web.ResponseMapper.decode;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.diagnosis.DiagnosisReplayService;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;


/**
 * 诊断复盘回放路由（DiagnosisReplayService 对照回放，BacktestModule）。
 */
public final class DiagnosisReplayHandlers {

    private DiagnosisReplayHandlers() {}

    public static final class Backtest implements RouteHandler {
        private final DiagnosisReplayService bt;
        private final LlmReadiness llm;
        public Backtest(@Inject DiagnosisReplayService bt, @Inject LlmReadiness llm) { this.llm = llm; this.bt = bt; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String code = decode(pathVar(ctx, "code"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : com.jujin.harness.market.TimeUtils.nowCn().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : com.jujin.harness.market.TimeUtils.nowCn();
            Market market = Market.detect(code);
            if (market != Market.CN) {
                ctx.sendJson(400, Map.of("error", "Backtest only supports A-shares")); return;
            }
            var stats = bt.run(code, Market.CN, from, to);
            var resp = new LinkedHashMap<String, Object>();
            resp.put("code", code); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("decision", !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "");
            resp.put("confidence", !stats.results().isEmpty() ? String.valueOf(stats.results().get(0).confidence()) : "0");
            resp.put("totalRuns", stats.totalRuns()); resp.put("wins", stats.wins());
            resp.put("losses", stats.losses());
            resp.put("winRate", String.format("%.1f%%", stats.winRate() * 100));
            resp.put("avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100));
            ctx.sendJson(200, resp);
        }
    }

    public static final class BatchBacktest implements RouteHandler {
        private final DiagnosisReplayService bt;
        private final AccountStore accounts;
        private final LlmReadiness llm;
        public BatchBacktest(@Inject DiagnosisReplayService bt, @Inject AccountStore accounts, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.bt = bt; this.accounts = accounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            Market m = Market.parse(pathVar(ctx, "market"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : com.jujin.harness.market.TimeUtils.nowCn().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : com.jujin.harness.market.TimeUtils.nowCn();
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var stocks = accounts.watchlist(account);

            var rows = new ArrayList<Map<String, Object>>();
            int totalWins = 0, totalRuns = 0;
            double totalReturn = 0;

            for (String code : stocks) {
                try {
                    var stats = bt.run(code, m, from, to);
                    if (stats.totalRuns() == 0) continue;
                    totalRuns += stats.totalRuns();
                    totalWins += stats.wins();
                    totalReturn += stats.avgReturn() * stats.totalRuns();
                    rows.add(Map.of(
                        "code", code,
                        "decision", !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "",
                        "runs", stats.totalRuns(), "wins", stats.wins(),
                        "winRate", String.format("%.1f%%", stats.winRate() * 100),
                        "avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100)));
                } catch (Exception e) {
                    rows.add(Map.of("code", code, "error", errorMessage(e)));
                }
            }

            double overallWinRate = totalRuns > 0 ? (double) totalWins / totalRuns * 100 : 0;
            double overallReturn = totalRuns > 0 ? totalReturn / totalRuns : 0;

            var resp = new LinkedHashMap<String, Object>();
            resp.put("market", m.name()); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("stocks", rows.size());
            resp.put("totalRuns", totalRuns); resp.put("totalWins", totalWins);
            resp.put("overallWinRate", String.format("%.1f%%", overallWinRate));
            resp.put("overallReturn", String.format("%+.2f%%", overallReturn));
            resp.put("results", rows);
            ctx.sendJson(200, resp);
        }
    }

    public static final class BatchBacktestCsv implements RouteHandler {
        private final DiagnosisReplayService bt;
        private final AccountStore accounts;
        private final LlmReadiness llm;
        public BatchBacktestCsv(@Inject DiagnosisReplayService bt, @Inject AccountStore accounts, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.bt = bt; this.accounts = accounts;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            Market m = Market.parse(pathVar(ctx, "market"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : com.jujin.harness.market.TimeUtils.nowCn().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : com.jujin.harness.market.TimeUtils.nowCn();
            var sb = new StringBuilder("code,decision,runs,wins,winRate,avgReturn\n");
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            for (String code : accounts.watchlist(account)) {
                try {
                    var stats = bt.run(code, m, from, to);
                    if (stats.totalRuns() == 0) continue;
                    String dec = !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "";
                    sb.append(code).append(",").append(dec)
                        .append(",").append(stats.totalRuns()).append(",").append(stats.wins())
                        .append(",").append(String.format("%.1f%%", stats.winRate() * 100))
                        .append(",").append(String.format("%+.2f%%", stats.avgReturn() * 100))
                        .append("\n");
                } catch (Exception e) {
                    sb.append(code).append(",error,,,,\n");
                }
            }
            ctx.sendJson(200, Map.of("csv", sb.toString(),
                "count", accounts.watchlist(queryParam(ctx, "account", AccountStore.DEFAULT_ID)).size()));
        }
    }
}
