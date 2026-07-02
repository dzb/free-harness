package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.*;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.analysis.handler.AnalysisHandlers.Serialize.decode;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * Backtest routes for AnalysisModule.
 */
public final class AnalysisBacktestHandlers {

    private AnalysisBacktestHandlers() {}

    public static final class Backtest implements RouteHandler {
        private final AnalyseGraph graph;
        private final KlineStore kline;
        private final FundamentalsClient fundClient;
        private final NewsClient newsClient;
        public Backtest(@Inject AnalyseGraph graph, @Inject KlineStore kline, @Inject FundamentalsClient fundClient, @Inject NewsClient newsClient) {
            this.graph = graph; this.kline = kline;
            this.fundClient = fundClient; this.newsClient = newsClient;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : LocalDate.now().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : LocalDate.now();
            Market market = Market.detect(code);
            if (market != Market.CN) {
                ctx.sendJson(400, Map.of("error", "Backtest only supports A-shares")); return;
            }
            var bt = new BacktestService(graph, kline, fundClient, newsClient);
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
        private final AnalyseGraph graph;
        private final KlineStore kline;
        private final WatchlistStore wl;
        private final FundamentalsClient fundClient;
        private final NewsClient newsClient;
        public BatchBacktest(@Inject AnalyseGraph graph, @Inject KlineStore kline,
                             @Inject WatchlistStore wl,
                             @Inject FundamentalsClient fundClient, @Inject NewsClient newsClient) {
            this.graph = graph; this.kline = kline; this.wl = wl;
            this.fundClient = fundClient; this.newsClient = newsClient;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(pathVar(ctx, "market").toUpperCase());
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : LocalDate.now().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : LocalDate.now();
            var stocks = wl.load(m);

            var rows = new ArrayList<Map<String, Object>>();
            int totalWins = 0, totalRuns = 0;
            double totalReturn = 0;

            for (String code : stocks) {
                try {
                    var bt = new BacktestService(graph, kline, fundClient, newsClient);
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
                    rows.add(Map.of("code", code, "error", e.getMessage()));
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
        private final AnalyseGraph graph;
        private final KlineStore kline;
        private final WatchlistStore wl;
        private final FundamentalsClient fundClient;
        private final NewsClient newsClient;
        public BatchBacktestCsv(@Inject AnalyseGraph graph, @Inject KlineStore kline,
                                @Inject WatchlistStore wl,
                                @Inject FundamentalsClient fundClient, @Inject NewsClient newsClient) {
            this.graph = graph; this.kline = kline; this.wl = wl;
            this.fundClient = fundClient; this.newsClient = newsClient;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(pathVar(ctx, "market").toUpperCase());
            String fromStr = queryParam(ctx, "from");
            String toStr = queryParam(ctx, "to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : LocalDate.now().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : LocalDate.now();
            var sb = new StringBuilder("code,decision,runs,wins,winRate,avgReturn\n");
            for (String code : wl.load(m)) {
                try {
                    var bt = new BacktestService(graph, kline, fundClient, newsClient);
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
            ctx.sendJson(200, Map.of("csv", sb.toString(), "count", wl.load(m).size()));
        }
    }
}
