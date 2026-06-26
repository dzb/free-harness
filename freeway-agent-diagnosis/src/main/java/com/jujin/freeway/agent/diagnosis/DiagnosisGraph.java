package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.AnalystReport;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.Decision;
import com.jujin.freeway.agent.diagnosis.LlmClient.Tool;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Multi-market stock diagnosis as a freeway-flow DAG.
 *
 * <pre>
 * Collect → fork(PARALLEL)
 *   ├ market ────────┐
 *   ├ fundamentals ──┤
 *   ├ sentiment ─────┤
 *   ├ news ──────────┤
 *   ├ policy ────────┤
 *   ├ lockup ────────┤
 *   └ hotMoney ──────┘
 *                    join(PARALLEL) → Manager → Bull → Bear → PM
 * </pre>
 */
public final class DiagnosisGraph {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisGraph.class);

    private final LlmClient fastLlm, deepLlm;
    private final QuoteService quoteService;
    private final BaiduKLineClient baiduKLine;
    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final UsQuoteClient usQuote;
    private final UsKLineClient usKLine;
    private final HkQuoteClient hkQuote;
    private final HkKLineClient hkKLine;

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          QuoteService quoteService, BaiduKLineClient baiduKLine,
                          NewsClient newsClient, FundFlowClient fundFlowClient) {
        this(fastLlm, deepLlm, quoteService, baiduKLine, newsClient, fundFlowClient,
            new UsQuoteClient(), new UsKLineClient(),
            new HkQuoteClient(), new HkKLineClient());
    }

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          QuoteService quoteService, BaiduKLineClient baiduKLine,
                          NewsClient newsClient, FundFlowClient fundFlowClient,
                          UsQuoteClient usQuote, UsKLineClient usKLine,
                          HkQuoteClient hkQuote, HkKLineClient hkKLine) {
        this.fastLlm = fastLlm;
        this.deepLlm = deepLlm;
        this.quoteService = quoteService;
        this.baiduKLine = baiduKLine;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.usQuote = usQuote;
        this.usKLine = usKLine;
        this.hkQuote = hkQuote;
        this.hkKLine = hkKLine;
    }

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN, null); }

    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    /** Diagnose with optional progress listener for SSE streaming. */
    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener) {
        String code = TickerResolver.resolve(ticker);
        if (code == null) code = TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting flow diagnosis for {} ({}) market={}", ticker, code, market);

        Graph graph = Graph.create("stock-diagnosis", spec -> {
            spec.addStart("s").linkAdd("collect");
            spec.addActivity("collect").task("@collect").linkAdd("fork");
            // Parallel fork: dispatches all 7 analysts concurrently
            spec.addParallel("fork")
                .linkAdd("market")
                .linkAdd("fundamentals")
                .linkAdd("sentiment")
                .linkAdd("news")
                .linkAdd("policy")
                .linkAdd("lockup")
                .linkAdd("hotMoney");
            // Each analyst → join stub
            spec.addActivity("market").task("@market").linkAdd("join");
            spec.addActivity("fundamentals").task("@fundamentals").linkAdd("join");
            spec.addActivity("sentiment").task("@sentiment").linkAdd("join");
            spec.addActivity("news").task("@news").linkAdd("join");
            spec.addActivity("policy").task("@policy").linkAdd("join");
            spec.addActivity("lockup").task("@lockup").linkAdd("join");
            spec.addActivity("hotMoney").task("@hotMoney").linkAdd("join");
            // Parallel join: waits for all 7 before proceeding
            spec.addParallel("join").linkAdd("manager");
            spec.addActivity("manager").task("@manager").linkAdd("bull");
            spec.addActivity("bull").task("@bull").linkAdd("bear");
            spec.addActivity("bear").task("@bear").linkAdd("pm");
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });

        FlowDriver driver = FlowDriverDefault.builder()
            .container(this::resolveTask)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

        FlowEngine engine = FlowEngine.newInstance(driver);
        FlowContext ctx = FlowContext.of();
        ctx.put("code", code);
        ctx.put("market", market);

        if (listener != null) ctx.put("_listener", listener);
        engine.eval(graph, ctx);
        var result = buildResult(code, ctx);
        if (listener != null) {
            listener.onEvent(DiagnosisEvent.result(result));
        }
        return result;
    }

    private TaskComponent resolveTask(String name) {
        return switch (name) {
            case "collect"      -> this::collectData;
            case "market"       -> (c, n) -> runAnalyst("market", AnalystPrompt.MARKET_ANALYST, c);
            case "fundamentals" -> (c, n) -> runAnalyst("fundamentals", AnalystPrompt.FUNDAMENTALS_ANALYST, c);
            case "sentiment"    -> (c, n) -> runNewsAnalyst("sentiment", AnalystPrompt.SENTIMENT_ANALYST, c);
            case "news"         -> (c, n) -> runNewsAnalyst("news", AnalystPrompt.NEWS_ANALYST, c);
            case "policy"       -> (c, n) -> runNewsAnalyst("policy", AnalystPrompt.POLICY_ANALYST, c);
            case "lockup"       -> (c, n) -> runNewsAnalyst("lockup", AnalystPrompt.LOCKUP_WATCHER, c);
            case "hotMoney"     -> (c, n) -> runNewsAnalyst("hotMoney", AnalystPrompt.HOT_MONEY_TRACKER, c);
            case "manager"      -> this::synthesize;
            case "bull"         -> (c, n) -> runDebate("bull", "bullish", c);
            case "bear"         -> (c, n) -> runDebate("bear", "bearish", c);
            case "pm"           -> this::decide;
            default -> null;
        };
    }

    // ── Task implementations ─────────────────────────────────────

    private static final Map<String, String> NODE_LABELS = Map.ofEntries(
        Map.entry("collect", "数据采集"),
        Map.entry("market", "技术分析"),
        Map.entry("fundamentals", "基本面分析"),
        Map.entry("sentiment", "情绪分析"),
        Map.entry("news", "新闻分析"),
        Map.entry("policy", "政策分析"),
        Map.entry("lockup", "解禁监控"),
        Map.entry("hotMoney", "游资追踪"),
        Map.entry("manager", "研报综合"),
        Map.entry("bull", "多方辩论"),
        Map.entry("bear", "空方辩论"),
        Map.entry("pm", "投资决策")
    );
    private static final Map<String, Integer> NODE_PROGRESS = Map.ofEntries(
        Map.entry("collect", 5),
        Map.entry("market", 12),
        Map.entry("fundamentals", 20),
        Map.entry("sentiment", 28),
        Map.entry("news", 36),
        Map.entry("policy", 44),
        Map.entry("lockup", 52),
        Map.entry("hotMoney", 60),
        Map.entry("manager", 72),
        Map.entry("bull", 80),
        Map.entry("bear", 88),
        Map.entry("pm", 95)
    );

    private void emit(FlowContext ctx, String node, String status, String message) {
        DiagnosisEvent.Listener l = ctx.getAs("_listener");
        if (l == null) return;
        String label = NODE_LABELS.getOrDefault(node, node);
        int progress = NODE_PROGRESS.getOrDefault(node, 50);
        if ("done".equals(status)) {
            String sentiment = ctx.getAs(node + "Sentiment");
            String summary = ctx.getAs(node + "Summary");
            l.onEvent(DiagnosisEvent.done(node, label, progress,
                sentiment != null ? sentiment : "neutral",
                summary != null ? summary : ""));
        } else {
            l.onEvent(DiagnosisEvent.start(node, label, progress));
        }
    }

    private void collectData(FlowContext ctx, Node node) {
        emit(ctx, "collect", "start", "");
        var listener = (DiagnosisEvent.Listener) ctx.getAs("_listener");
        String code = ctx.getAs("code");
        Market market = ctx.getAs("market");
        try {
            String name, dataCtx;
            if (market == Market.US) {
                var q = usQuote.fetch(code);
                name = q.name();
                var bars = usKLine.fetch(code);
                dataCtx = String.format("美股 %s (%s) 现价 %s K线 %d bars", name, code, q.curPrice(), bars.size());
                ctx.put("bars", bars);
            } else if (market == Market.HK) {
                var q = hkQuote.fetch(code);
                name = q.name();
                var bars = hkKLine.fetchHk(code, "1y");
                dataCtx = String.format("港股 %s (%s) 现价 %s K线 %d bars", name, code, q.curPrice(), bars.size());
                ctx.put("bars", bars);
            } else {
                StockQuote q = quoteService.snapshot(code);
                name = q.name();
                List<BaiduKLineClient.BaiduKLine> bars = baiduKLine.fetchRecent(code, 60);
                dataCtx = new StringBuilder()
                    .append("股票: ").append(name).append(" (").append(code).append(")\n")
                    .append("日期: ").append(LocalDate.now()).append("\n\n")
                    .append("现价: ").append(q.curPrice()).append("\n")
                    .append("PE(TTM): ").append(q.peTTM()).append("\n")
                    .append("PB: ").append(q.pb()).append("\n")
                    .append("总市值(亿): ").append(q.totalValue()).append("\n\n")
                    .append("最近60日K线(日期,开,高,低,收,量):\n")
                    .append(formatBars(bars)).toString();
                ctx.put("bars", bars);
            }
            ctx.put("name", name);
            ctx.put("dataContext", dataCtx);
            // Pre-fetch news once for all news-based analysts
            try {
                var articles = newsClient.fetch(code, name, market);
                ctx.put("newsText", NewsClient.formatArticles(articles));
                LOG.info("Fetched {} news articles for {}", articles.size(), code);
            } catch (Exception e) {
                ctx.put("newsText", "暂无相关新闻。");
                LOG.warn("News fetch failed for {}: {}", code, e.getMessage());
            }
            // Pre-fetch fund flow data for CN stocks
            if (market == Market.CN) {
                try {
                    var ff = fundFlowClient.fetch(code);
                    var nb = fundFlowClient.fetchNorthboundNet();
                    ctx.put("fundFlowData", FundFlowClient.format(ff, nb));
                    LOG.info("Fetched fund flow data for {}", code);
                } catch (Exception e) {
                    ctx.put("fundFlowData", "资金流向数据暂不可用。");
                    LOG.warn("Fund flow fetch failed for {}: {}", code, e.getMessage());
                }
            }
            LOG.info("Collected data for {}: name={}", code, name);
            emit(ctx, "collect", "done", "");
        } catch (Exception e) {
            LOG.error("Data collection failed for {}", code, e);
            emit(ctx, "collect", "error", e.getMessage());
            ctx.stop();
        }
    }

    private String buildContext(String name, String code, java.math.BigDecimal price, int barCount) {
        return String.format("股票: %s (%s)\n日期: %s\n现价: %s\nK线: %d bars", name, code, LocalDate.now(), price, barCount);
    }

    private void runAnalyst(String role, String prompt, FlowContext ctx) {
        emit(ctx, role, "start", "");
        try {
            JsonObject r = fastLlm.chatStructured(prompt, ctx.<String>getAs("dataContext"));
            ctx.put(role + "Summary", nv(r, "summary", "无分析"));
            ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
            LOG.info("{} analyst: sentiment={}", role, ctx.getAs(role + "Sentiment"));
            emit(ctx, role, "done", "");
        } catch (Exception e) {
            LOG.error("{} analyst failed", role, e);
            ctx.put(role + "Summary", "分析失败: " + e.getMessage());
            ctx.put(role + "Sentiment", "neutral");
            emit(ctx, role, "error", e.getMessage());
        }
    }

    /** Single tool for supplementary search — analysts use this to fill gaps. */
    private static final List<Tool> ANALYST_TOOLS = List.of(
        new Tool("searchNews", """
            Search for supplementary financial news when the shared news batch
            lacks your area-specific details. Only call this if you truly need
            more data — analyze the provided content first.
            """,
            Map.of("type", "object",
                "properties", Map.of(
                    "query", Map.of("type", "string",
                        "description", "Search query in Chinese, e.g. '白酒 消费税 政策'")
                ),
                "required", List.of("query")))
    );

    /** Run a news-based analyst: all start from shared news → FC for calibration. */
    private void runNewsAnalyst(String role, String prompt, FlowContext ctx) {
        String code = ctx.getAs("code");
        String name = ctx.getAs("name");
        Market market = ctx.getAs("market");
        emit(ctx, role, "start", "");
        try {
            // All analysts start from the same shared news batch
            String newsText = ctx.getAs("newsText");
            if (newsText == null || newsText.isBlank()) newsText = "暂无相关新闻。";
            // Append role-specific hint to guide the analyst's focus
            String hint = switch (role) {
                case "sentiment" -> "\n\n[你的任务是分析市场情绪和散户舆论走向]";
                case "news"      -> "\n\n[你的任务是分类新闻事件为利好/利空/中性，评估影响]";
                case "policy"    -> "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响]";
                case "lockup"    -> "\n\n[你的任务是关注解禁、减持、大股东动向相关风险]";
                case "hotMoney"  -> "\n\n[你的任务是分析资金流向、游资动向和成交量异常]";
                default          -> "";
            };
            newsText += hint;
            // Append fund flow data for hotMoney analyst
            if ("hotMoney".equals(role) && market == Market.CN) {
                String ff = ctx.getAs("fundFlowData");
                if (ff != null && !ff.isBlank()) newsText += "\n\n" + ff;
            }

            LlmClient.ToolExecutor executor = (toolName, args) -> {
                if ("searchNews".equals(toolName)) {
                    String q = args.getString("query");
                    if (q == null) return "Error: query required";
                    var results = newsClient.search(q, market);
                    LOG.info("  {} calibration search: '{}' → {} articles",
                        role, q, results.size());
                    return NewsClient.formatArticles(results);
                }
                return "Unknown tool";
            };
            JsonObject r = fastLlm.chatWithTools(prompt, newsText,
                ANALYST_TOOLS, executor, 1 /* max 1 round */);
            ctx.put(role + "Summary", nv(r, "summary", "无" + role + "分析"));
            ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
            LOG.info("{} analyst for {}: sentiment={}",
                role, code, ctx.getAs(role + "Sentiment"));
            emit(ctx, role, "done", "");
        } catch (Exception e) {
            LOG.warn("{} analysis failed for {}: {}", role, code, e.getMessage());
            ctx.put(role + "Summary", role + "分析暂不可用");
            ctx.put(role + "Sentiment", "neutral");
            emit(ctx, role, "error", e.getMessage());
        }
    }

    /** Tools available to the Manager for filling information gaps. */

    private static final List<Tool> MANAGER_TOOLS = List.of(
        new Tool("searchNews", """
            Search financial news for specific topics related to the stock.
            Use this when analyst reports mention a topic that needs deeper investigation,
            or when reports disagree and you need additional context.
            """,
            Map.of("type", "object",
                "properties", Map.of(
                    "query", Map.of("type", "string",
                        "description", "Search query, e.g. '白酒 消费税 2026'")
                ),
                "required", List.of("query"))),
        new Tool("getFundFlow", """
            Get structured capital flow data for the stock (A-shares only).
            Returns main force net flow, order-size breakdown, and northbound data.
            Use this when the hot money report lacks quantitative data.
            """,
            Map.of("type", "object",
                "properties", Map.of(
                    "code", Map.of("type", "string",
                        "description", "Stock code, e.g. '600519'")
                ),
                "required", List.of("code")))
    );

    private void synthesize(FlowContext ctx, Node node) {
        emit(ctx, "manager", "start", "");
        String code = ctx.getAs("code");
        String name = ctx.getAs("name");
        Market market = ctx.getAs("market");

        String ctx2 = "技术面:\n" + ctx.<String>getAs("marketSummary")
            + "\n\n基本面:\n" + ctx.<String>getAs("fundamentalsSummary")
            + "\n\n市场情绪:\n" + ctx.<String>getAs("sentimentSummary")
            + "\n\n财经新闻:\n" + ctx.<String>getAs("newsSummary")
            + "\n\n政策分析:\n" + ctx.<String>getAs("policySummary")
            + "\n\n解禁监控:\n" + ctx.<String>getAs("lockupSummary")
            + "\n\n资金流向:\n" + ctx.<String>getAs("hotMoneySummary");

        try {
            LlmClient.ToolExecutor executor = (toolName, args) -> {
                LOG.info("Manager called tool: {} args={}", toolName,
                    args != null ? args.toString() : "{}");
                if ("searchNews".equals(toolName)) {
                    String query = args.getString("query");
                    if (query == null) return "Error: query is required";
                    var articles = newsClient.search(query, market);
                    return NewsClient.formatArticles(articles);
                } else if ("getFundFlow".equals(toolName)) {
                    if (market != Market.CN) return "Fund flow data only available for A-shares";
                    var ff = fundFlowClient.fetch(code);
                    var nb = fundFlowClient.fetchNorthboundNet();
                    return FundFlowClient.format(ff, nb);
                }
                return "Unknown tool: " + toolName;
            };

            JsonObject t = deepLlm.chatWithTools(
                AnalystPrompt.RESEARCH_MANAGER, ctx2,
                MANAGER_TOOLS, executor, 3 /* max 3 rounds */);
            ctx.put("thesis", nv(t, "thesis", ctx2));
            emit(ctx, "manager", "done", "");
        } catch (Exception e) {
            LOG.error("Manager failed", e);
            ctx.put("thesis", ctx2);
            emit(ctx, "manager", "error", e.getMessage());
        }
    }

    private void runDebate(String role, String stance, FlowContext ctx) {
        emit(ctx, role, "start", "");
        String p = String.format(AnalystPrompt.DEBATE_PROMPT, role, stance, ctx.<String>getAs("thesis"), role);
        try {
            JsonObject r = fastLlm.chatStructured("Output valid JSON.", p);
            ctx.put(role + "Argument", nv(r, "argument", ""));
            emit(ctx, role, "done", "");
        } catch (Exception e) {
            LOG.error("{} debate failed", role, e);
            ctx.put(role + "Argument", role + "辩论失败");
            emit(ctx, role, "error", e.getMessage());
        }
    }

    private void decide(FlowContext ctx, Node node) {
        emit(ctx, "pm", "start", "");
        String debate = "多方:\n" + ctx.<String>getAs("bullArgument") + "\n\n空方:\n" + ctx.<String>getAs("bearArgument");
        try {
            JsonObject d = deepLlm.chatStructured(AnalystPrompt.PORTFOLIO_MANAGER,
                ctx.<String>getAs("thesis") + "\n\n辩论:\n" + debate);
            ctx.put("decision", nv(d, "decision", "HOLD"));
            ctx.put("confidence", nv(d, "confidence", "50"));
            ctx.put("reasoning", nv(d, "reasoning", ""));
            emit(ctx, "pm", "done", "");
        } catch (Exception e) {
            LOG.error("PM failed", e);
            ctx.put("decision", "HOLD");
            ctx.put("confidence", "50");
            ctx.put("reasoning", "异常: " + e.getMessage());
            emit(ctx, "pm", "error", e.getMessage());
        }
    }

    // ── Helpers ───────────────────────────────────────────────────

    private static String formatBars(List<BaiduKLineClient.BaiduKLine> bars) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - n); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",").append(b.open()).append(",").append(b.high())
              .append(",").append(b.low()).append(",").append(b.close()).append(",").append(b.volume());
            if (b.ma5() != null) sb.append(",MA5=").append(b.ma5());
            if (b.ma20() != null) sb.append(",MA20=").append(b.ma20());
            sb.append("\n");
        }
        return sb.toString();
    }

    private DiagnosisResult buildResult(String code, FlowContext ctx) {
        Decision dec = switch (ctx.<String>getOrDefault("decision", "HOLD")) {
            case "BUY" -> Decision.BUY; case "SELL" -> Decision.SELL; default -> Decision.HOLD;
        };
        List<AnalystReport> reports = new ArrayList<>();
        reports.add(new AnalystReport("market", ctx.getAs("marketSummary"), ctx.getAs("marketSentiment")));
        reports.add(new AnalystReport("fundamentals", ctx.getAs("fundamentalsSummary"), ctx.getAs("fundamentalsSentiment")));
        reports.add(new AnalystReport("sentiment", ctx.getAs("sentimentSummary"), ctx.getAs("sentimentSentiment")));
        reports.add(new AnalystReport("news", ctx.getAs("newsSummary"), ctx.getAs("newsSentiment")));
        reports.add(new AnalystReport("policy", ctx.getAs("policySummary"), ctx.getAs("policySentiment")));
        reports.add(new AnalystReport("lockup", ctx.getAs("lockupSummary"), ctx.getAs("lockupSentiment")));
        reports.add(new AnalystReport("hotMoney", ctx.getAs("hotMoneySummary"), ctx.getAs("hotMoneySentiment")));
        return new DiagnosisResult(code, ctx.getAs("name"), LocalDate.now().toString(),
            dec, new BigDecimal(ctx.<String>getOrDefault("confidence", "50")),
            ctx.<String>getOrDefault("reasoning", ""),
            reports,
            "多方:\n" + ctx.<String>getAs("bullArgument") + "\n\n空方:\n" + ctx.<String>getAs("bearArgument"));
    }

    private static String nv(JsonObject obj, String key, String def) {
        if (obj == null) return def;
        String v = obj.getString(key);
        return v != null ? v : def;
    }
}
