package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.PortfolioService;
import com.jujin.agent.data.client.MootdxClient;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;
import com.jujin.agent.analyst.store.DiagnosisStoreV2;
import com.jujin.agent.data.client.FundamentalsClient;
import com.jujin.agent.data.client.TencentQuoteClient;
import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.data.DataFeed;
import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.service.WatchlistStore;

/**
 * Operational routes for analysis-related monitoring and portfolio control.
 */
public final class AnalysisOpsHandlers {

    private AnalysisOpsHandlers() {}

    public static final class Sentiment implements RouteHandler {
        private final WatchlistStore wl;
        private final DiagnosisStoreV2 store;
        public Sentiment(@Inject WatchlistStore wl, @Inject DiagnosisStoreV2 store) {
            this.wl = wl; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(pathVar(ctx, "market").toUpperCase());
            var stocks = wl.load(m);
            int bullish = 0, bearish = 0, total = 0;
            for (String code : stocks) {
                var h = store.query(code, 1);
                if (h.isEmpty()) continue; total++;
                String dec = (String) h.get(0).get("decision");
                if ("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) bullish++;
                else if ("SELL".equals(dec) || "UNDERWEIGHT".equals(dec)) bearish++;
            }
            double pct = total > 0 ? (double) bullish / total * 100 : 0;
            ctx.sendJson(200, Map.of("market", m.name(), "total", total,
                "bullish", bullish, "bearish", bearish, "neutral", total - bullish - bearish,
                "temperature", pct > 60 ? "偏热" : pct > 40 ? "中性" : "偏冷",
                "bullRatio", String.format("%.0f%%", pct)));
        }
    }

    public static final class Pulse implements RouteHandler {
        private final DataFeed feed;
        private final DiagnosisStoreV2 store;
        public Pulse(@Inject DataFeed feed, @Inject DiagnosisStoreV2 store) {
            this.feed = feed; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            var pulse = new LinkedHashMap<String, Object>();
            pulse.put("code", code); pulse.put("market", market.name());
            try {
                var items = feed.fetch(DataTopic.QUOTE, code, market);
                if (!items.isEmpty()) pulse.put("quote", items.get(0).content());
            } catch (Exception ignored) {}
            var history = store.query(code, 1);
            if (!history.isEmpty()) pulse.put("lastDiagnosis", history.get(0));
            ctx.sendJson(200, pulse);
        }
    }

    public static final class WatchlistOverview implements RouteHandler {
        private final WatchlistStore wl;
        private final TencentQuoteClient tc;
        private final DiagnosisStoreV2 store;
        private final FundamentalsClient fundamentals;
        public WatchlistOverview(@Inject WatchlistStore wl, @Inject TencentQuoteClient tc,
                                 @Inject DiagnosisStoreV2 store,
                                 @Inject FundamentalsClient fundamentals) {
            this.wl = wl; this.tc = tc; this.store = store; this.fundamentals = fundamentals;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(pathVar(ctx, "market").toUpperCase());
            var stocks = wl.load(m);
            var overview = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var q = tc.fetchOne(StockIdentity.of(code, m));
                    var history = store.query(code, 1);
                    var item = new LinkedHashMap<String, Object>();
                    item.put("code", code);
                    if (q != null) {
                        item.put("name", q.name()); item.put("price", q.curPrice());
                        item.put("changePct", q.changePctComputed()); item.put("pe", q.pe());
                        // Compute TTM PE from quarterly financials (A-share only)
                        if (m == Market.CN && q.curPrice() != null) {
                            var ttmEps = fundamentals.computeTtmEps(code);
                            if (ttmEps != null && ttmEps.signum() != 0)
                                item.put("peTtm", q.curPrice().divide(ttmEps, 2, java.math.RoundingMode.HALF_UP));
                        }
                    }
                    if (!history.isEmpty()) {
                        item.put("lastDecision", history.get(0).get("decision"));
                        item.put("lastDate", history.get(0).get("date"));
                    }
                    overview.add(item);
                } catch (Exception e) {
                    overview.add(Map.of("code", code, "error", e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", overview.size(), "stocks", overview));
        }
    }

    public static final class PortfolioStateRoute implements RouteHandler {
        private final PortfolioService pf;
        public PortfolioStateRoute(@Inject PortfolioService pf) { this.pf = pf; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var s = pf.state();
            ctx.sendJson(200, Map.of("cash", s.cash().toString(),
                "holdings", s.holdings().stream().map(h -> Map.of(
                    "code", h.code(), "name", h.name(), "shares", h.shares(),
                    "costBasis", h.costBasis().toString())).toList(),
                "trades", s.trades().size(),
                "pnl", String.format("%.2f", s.pnl()),
                "pnlPct", String.format("%+.2f%%", s.pnlPct())));
        }
    }

    public static final class PortfolioExecute implements RouteHandler {
        private final AnalyseGraph graph;
        private final PortfolioService pf;
        private final TencentQuoteClient tc;
        public PortfolioExecute(@Inject AnalyseGraph graph, @Inject PortfolioService pf,
                                 @Inject TencentQuoteClient tc) {
            this.graph = graph; this.pf = pf; this.tc = tc;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code == null) { ctx.sendJson(400, Map.of("error", "code required")); return; }
            Market market = Market.detect(code);
            var result = graph.diagnose(code, market);
            var price = tc.fetchOne(StockIdentity.of(code, market));
            var trade = pf.execute(result, price != null ? price.curPrice() : null, market);
            ctx.sendJson(200, Map.of("trade", trade != null ? trade.decision().name() : "HOLD",
                "cash", pf.state().cash().toString()));
        }
    }
}
