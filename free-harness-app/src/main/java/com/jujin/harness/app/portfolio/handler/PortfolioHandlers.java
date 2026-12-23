package com.jujin.harness.app.portfolio.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.app.portfolio.AccountTradingService;
import com.jujin.harness.app.portfolio.PortfolioFactorAttributionService;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 组合与自选观测路由（持仓 / 交易执行 / 自选总览 / 市场情绪 / 个股脉搏，PortfolioModule）。
 */
public final class PortfolioHandlers {

    private PortfolioHandlers() {}

    public static final class Sentiment implements RouteHandler {
        private final AccountStore accounts;
        private final JsonlDiagnosisStore store;
        private final AdminAuth auth;
        public Sentiment(@Inject AccountStore accounts, @Inject JsonlDiagnosisStore store,
                         @Inject AdminAuth auth) {
            this.accounts = accounts; this.store = store; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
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
        private final JsonlDiagnosisStore store;
        private final AdminAuth auth;
        public Pulse(@Inject DataFeed feed, @Inject JsonlDiagnosisStore store,
                     @Inject AdminAuth auth) {
            this.feed = feed; this.store = store; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String code = pathVar(ctx, "code");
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
        private final com.jujin.harness.market.service.QuoteService quotes;
        private final JsonlDiagnosisStore store;
        private final FundamentalsClient fundamentals;
        private final AdminAuth auth;
        public WatchlistOverview(@Inject AccountStore accounts,
                                 @Inject com.jujin.harness.market.service.QuoteService quotes,
                                 @Inject JsonlDiagnosisStore store,
                                 @Inject FundamentalsClient fundamentals,
                                 @Inject AdminAuth auth) {
            // 审计 2026-11-18 P2-1：走 QuoteService 统一门面（腾讯→新浪回退链），
            // 不再直连 TencentQuoteClient——腾讯限流时自选总览不再整体失效
            this.accounts = accounts; this.quotes = quotes; this.store = store; this.fundamentals = fundamentals;
            this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            Market m = Market.parse(pathVar(ctx, "market"));
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            var stocks = accounts.watchlist(account);
            var overview = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var q = quotes.snapshot(code);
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

    public static final class PortfolioState implements RouteHandler {
        private final AccountTradingService pf;
        private final AccountStore accounts;
        private final AdminAuth auth;
        public PortfolioState(@Inject AccountTradingService pf, @Inject AccountStore accounts,
                              @Inject AdminAuth auth) {
            this.pf = pf; this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            if (accounts.account(account) == null) {
                ctx.sendJson(400, Map.of("error", "账户不存在: " + account)); return;
            }
            var s = pf.state(account, 50);
            ctx.sendJson(200, Map.of("account", account,
                "cash", s.cash().toString(),
                "holdings", s.holdings().stream().map(h -> Map.of(
                    "code", h.code(), "name", h.name(), "shares", h.shares(),
                    "costBasis", h.costBasis().toString())).toList(),
                "trades", s.trades().size(),
                "pnl", String.format("%.2f", s.pnl()),
                "pnlPct", String.format("%+.2f%%", s.pnlPct()),
                "totalValue", s.totalValue().toString(),
                "valuation", "market-price (fallback cost)"));
        }
    }

    /** GET /api/portfolio/factor-exposure?account=default — current factor exposure & score attribution. */
    public static final class PortfolioFactorExposure implements RouteHandler {
        private final PortfolioFactorAttributionService attribution;
        private final AccountStore accounts;
        private final AdminAuth auth;
        public PortfolioFactorExposure(@Inject PortfolioFactorAttributionService attribution,
                                       @Inject AccountStore accounts, @Inject AdminAuth auth) {
            this.attribution = attribution; this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            if (accounts.account(account) == null) {
                ctx.sendJson(400, Map.of("error", "账户不存在: " + account)); return;
            }
            ctx.sendJson(200, attribution.attribution(account));
        }
    }

    /**
     * 组合成交 —— 诊断 + 成交一次完成。
     *
     * <p><b>审计 2026-11-18-R2 A3</b>：此前直接 `graph.diagnose(...)`，绕过
     * {@link DiagnosisRunService} 的缓存/指纹/在途守卫/统一账本——真实账户接口反而
     * 最缺护栏（连点或脚本重试会重复跑 full DAG，15 分钟级）。现在统一走 run service，
     * 且强制 mode=full（quick 不得驱动真实成交）。
     *
     * <p>响应语义修正：`trade == null` 不再伪装成 "HOLD"——区分
     * {@code NO_TRADE}（诊断结论就是不交易）与 {@code REJECTED}（有结论但被交易约束拒绝），
     * 并给出原因。
     */
    public static final class PortfolioExecute implements RouteHandler {
        private final com.jujin.harness.app.diagnosis.DiagnosisRunService runService;
        private final AccountTradingService pf;
        private final AccountStore accounts;
        private final com.jujin.harness.market.service.QuoteService quotes;
        private final LlmReadiness llm;
        private final AdminAuth auth;
        public PortfolioExecute(@Inject com.jujin.harness.app.diagnosis.DiagnosisRunService runService,
                                 @Inject AccountTradingService pf,
                                 @Inject AccountStore accounts,
                                 @Inject com.jujin.harness.market.service.QuoteService quotes,
                                 @Inject LlmReadiness llm,
                                 @Inject AdminAuth auth) {
            this.llm = llm;
            this.runService = runService; this.pf = pf; this.accounts = accounts; this.quotes = quotes;
            this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String rawCode = queryParam(ctx, "code");
            if (rawCode == null || rawCode.isBlank()) {
                ctx.sendJson(400, Map.of("error", "code required")); return;
            }
            String code = com.jujin.harness.market.TickerNormalizer.normalize(rawCode);
            if (code == null || code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "非法股票代码: " + rawCode)); return;
            }
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            Market market = Market.detect(code);
            var acct = accounts.account(account);
            if (acct == null) {
                ctx.sendJson(400, Map.of("error", "账户不存在: " + account)); return;
            }

            // 统一诊断入口：缓存/指纹/在途 409/统一账本全部生效；真实成交强制 full DAG
            // （quick 无投资计划/仓位，不允许驱动真金白银）
            var style = com.jujin.harness.diagnosis.InvestStyleProfile.of(acct.investStyle());
            com.jujin.harness.diagnosis.DiagnosisResult result;
            try {
                var out = runService.run(new com.jujin.harness.app.diagnosis.DiagnosisRunService.Request(
                    market, code, style, com.jujin.harness.diagnosis.dag.PipelineContract.MODE_FULL, account, null, null, true));
                // 缓存命中 = 拒绝执行（有意设计，审计 2026-11-18 A3 确认）：真金白银路径的
                // interlock——成交只吃"本次新鲜计算"的 full DAG 结论；同日缓存命中说明
                // 该结论产自此前一次 run（盘后数据/配置可能已变），不允许直接驱动成交。
                // 出路是显式 rerun 刷新——把"要不要用旧结论"的决定权留给用户而不是静默放行。
                if (out.isCached()) {
                    ctx.sendJson(409, Map.of(
                        "error", "今日已有同配置正式诊断（缓存命中）——真实成交只执行新鲜诊断，不重复消费缓存结论",
                        "hint", "如需按最新数据成交，请在对话中重新运行诊断（run_diagnosis）刷新后重试",
                        "cachedDecision", out.cached().get().getOrDefault("decision", "HOLD")));
                    return;
                }
                result = out.result();
            } catch (com.jujin.harness.app.diagnosis.DiagnosisRunService.InFlightException e) {
                ctx.sendJson(409, Map.of("error", e.getMessage()));
                return;
            }
            if (result == null || result.decision() == null) {
                ctx.sendJson(409, Map.of("error", "诊断未产出有效决策，拒绝成交"));
                return;
            }
            if (result.isFailed()) {
                ctx.sendJson(409, Map.of("error", "诊断失败，拒绝成交"));
                return;
            }

            var price = quotes.snapshot(code);
            if (price == null || price.curPrice() == null || price.curPrice().signum() <= 0) {
                ctx.sendJson(503, Map.of("error", "行情不可得，无法成交",
                    "diagnosis", Map.of("decision", result.decision().name(),
                        "position", result.position())));
                return;
            }
            var trade = pf.execute(account, result, price.curPrice(), market);

            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("account", account);
            body.put("diagnosis", Map.of("decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position()));
            if (trade != null) {
                body.put("trade", trade.decision().name());
                body.put("researchDecision", trade.researchDecision());
                body.put("shares", trade.shares());
                body.put("price", trade.price());
                body.put("fee", trade.fee());
            } else {
                // 区分"结论就是不交易"与"被交易约束拒绝"
                boolean decisionIsNoTrade = result.decision() == com.jujin.harness.diagnosis.DiagnosisResult.Decision.HOLD
                    || ((result.decision() == com.jujin.harness.diagnosis.DiagnosisResult.Decision.BUY
                        || result.decision() == com.jujin.harness.diagnosis.DiagnosisResult.Decision.OVERWEIGHT)
                        && result.position() != null && result.position().signum() == 0);
                body.put("trade", decisionIsNoTrade ? "NO_TRADE" : "REJECTED");
                body.put("rejectedReason", decisionIsNoTrade
                    ? "诊断结论为持有/目标仓位 0，无成交动作"
                    : "成交被约束拒绝（整手/现金不足/T+1/涨跌停/已在目标仓位）");
            }
            body.put("cash", pf.state(account, 1).cash().toString());
            ctx.sendJson(200, body);
        }
    }
}
