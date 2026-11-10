package com.jujin.harness.analysis.handler;

import com.jujin.harness.analysis.PortfolioService;
import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.store.DiagnosisStoreV2;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import static com.jujin.harness.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * Operational routes for analysis-related monitoring and portfolio control.
 */
public final class AnalysisOpsHandlers {

    private AnalysisOpsHandlers() {}

    public static final class Sentiment implements RouteHandler {
        private final AccountStore accounts;
        private final DiagnosisStoreV2 store;
        public Sentiment(@Inject AccountStore accounts, @Inject DiagnosisStoreV2 store) {
            this.accounts = accounts; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.parse(pathVar(ctx, "market"));
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var stocks = accounts.watchlist(account);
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
        private final AccountStore accounts;
        private final TencentQuoteClient tc;
        private final DiagnosisStoreV2 store;
        private final FundamentalsClient fundamentals;
        public WatchlistOverview(@Inject AccountStore accounts, @Inject TencentQuoteClient tc,
                                 @Inject DiagnosisStoreV2 store,
                                 @Inject FundamentalsClient fundamentals) {
            this.accounts = accounts; this.tc = tc; this.store = store; this.fundamentals = fundamentals;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.parse(pathVar(ctx, "market"));
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var stocks = accounts.watchlist(account);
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
                    overview.add(Map.of("code", code, "error", errorMessage(e)));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", overview.size(), "stocks", overview));
        }
    }

    public static final class PortfolioStateRoute implements RouteHandler {
        private final PortfolioService pf;
        public PortfolioStateRoute(@Inject PortfolioService pf) { this.pf = pf; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var s = pf.state(account, 50);
            ctx.sendJson(200, Map.of("account", account,
                "cash", s.cash().toString(),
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
        private final AccountStore accounts;
        private final TencentQuoteClient tc;
        private final LlmReadiness llm;
        public PortfolioExecute(@Inject AnalyseGraph graph, @Inject PortfolioService pf,
                                 @Inject AccountStore accounts,
                                 @Inject TencentQuoteClient tc, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.pf = pf; this.accounts = accounts; this.tc = tc;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String code = queryParam(ctx, "code");
            if (code == null) { ctx.sendJson(400, Map.of("error", "code required")); return; }
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            Market market = Market.detect(code);
            // 诊断风格取账户配置（多账户的核心语义）
            var acct = accounts.account(account);
            var result = graph.diagnose(code, market, null,
                acct != null ? acct.investStyle() : null);
            var price = tc.fetchOne(StockIdentity.of(code, market));
            var trade = pf.execute(account, result, price != null ? price.curPrice() : null, market);
            ctx.sendJson(200, Map.of("account", account,
                "trade", trade != null ? trade.decision().name() : "HOLD",
                "cash", pf.state(account, 1).cash().toString()));
        }
    }
}
