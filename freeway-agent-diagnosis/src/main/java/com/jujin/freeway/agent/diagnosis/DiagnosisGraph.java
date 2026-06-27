package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.AgentEvent;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.AnalystReport;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.Decision;
import com.jujin.freeway.agent.diagnosis.LlmClient.Tool;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.EventBus;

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
 * Collect → fork(PARALLEL) 7 analysts → join(PARALLEL) → Manager
 *   → Bull0 → Bear0 → Bull1 → Bear1 → Bull2 → Bear2  (3 rounds)
 *   → Plan → Trader
 *   → riskFork ── aggressive ──┐
 *               ├─ neutral ────┤
 *               └─ conservative┘
 *   → riskJoin → PM(position + decision)
 * </pre>
 */
public final class DiagnosisGraph {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisGraph.class);
    private static final int DEBATE_ROUNDS = Integer.parseInt(
        System.getProperty("DIAGNOSIS_DEBATE_ROUNDS",
            System.getenv().getOrDefault("DIAGNOSIS_DEBATE_ROUNDS", "3")));
    private static final int RISK_DEBATE_ROUNDS = Integer.parseInt(
        System.getProperty("DIAGNOSIS_RISK_ROUNDS",
            System.getenv().getOrDefault("DIAGNOSIS_RISK_ROUNDS", "2")));

    private final LlmClient fastLlm, deepLlm;
    private final QuoteService quoteService;
    private final BaiduKLineClient baiduKLine;
    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final UsQuoteClient usQuote;
    private final UsKLineClient usKLine;
    private final HkQuoteClient hkQuote;
    private final HkKLineClient hkKLine;
    private final DiagnosisMemory memory;
    private final SignalDataClient signalDataClient;
    private final com.jujin.freeway.agent.data.db.KLineRepository klineRepo;
    private final FundamentalsClient fundamentalsClient;
    private final com.jujin.freeway.agent.data.spi.DataSource dataSource;
    private volatile EventBus eventBus;

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          com.jujin.freeway.agent.data.spi.DataSource dataSource,
                          QuoteService quoteService, BaiduKLineClient baiduKLine,
                          NewsClient newsClient, FundFlowClient fundFlowClient,
                          DiagnosisMemory memory, com.jujin.freeway.agent.data.db.KLineRepository klineRepo) {
        this(fastLlm, deepLlm, quoteService, baiduKLine, newsClient, fundFlowClient,
            new UsQuoteClient(), new UsKLineClient(),
            new HkQuoteClient(), new HkKLineClient(), memory, new SignalDataClient(), klineRepo, dataSource);
    }

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          QuoteService quoteService, BaiduKLineClient baiduKLine,
                          NewsClient newsClient, FundFlowClient fundFlowClient,
                          UsQuoteClient usQuote, UsKLineClient usKLine,
                          HkQuoteClient hkQuote, HkKLineClient hkKLine,
                          DiagnosisMemory memory, SignalDataClient signalDataClient,
                          com.jujin.freeway.agent.data.db.KLineRepository klineRepo,
                          com.jujin.freeway.agent.data.spi.DataSource dataSource) {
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
        this.memory = memory;
        this.signalDataClient = signalDataClient;
        this.klineRepo = klineRepo;
        this.fundamentalsClient = new FundamentalsClient();
        this.dataSource = dataSource;
    }

    /** Set EventBus after container initialization (for EventBus events). */
    public void setEventBus(EventBus bus) { this.eventBus = bus; }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: deferred reflection on prior decisions
    // ═══════════════════════════════════════════════════════════════

    /**
     * Resolve a pending decision: fetch current price vs decision-date price,
     * compute raw + alpha returns, generate LLM reflection, store in memory.
     */
    private void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending) {
        final BigDecimal priceNow = fetchCurrentPrice(code, market);
        final BigDecimal priceThen = fetchHistoricalPrice(code, market);
        if (priceNow == null || priceThen == null || priceThen.signum() == 0) return;

        double rawReturn = priceNow.subtract(priceThen)
            .divide(priceThen, 4, java.math.RoundingMode.HALF_UP).doubleValue();
        double alphaReturn = rawReturn; // simplified: no benchmark yet (P1)
        int holdingDays = (int) java.time.temporal.ChronoUnit.DAYS.between(
            LocalDate.parse(pending.date()), LocalDate.now());

        try {
            String reflection = generateReflection(pending, rawReturn, alphaReturn, holdingDays);
            memory.resolve(code, new DiagnosisMemory.Outcome(rawReturn, alphaReturn, holdingDays, reflection));
            LOG.info("Reflection resolved for {}: raw={:+.1%}", code, rawReturn * 100);
        } catch (Exception e) {
            LOG.warn("Reflection generation failed for {}: {}", code, e.getMessage());
        }
    }

    private BigDecimal fetchCurrentPrice(String code, Market market) {
        try {
            return switch (market) {
                case US -> { var q = usQuote.fetch(code); yield q != null ? q.curPrice() : null; }
                case HK -> { var q = hkQuote.fetch(code); yield q != null ? q.curPrice() : null; }
                default -> { var q = quoteService.snapshot(code); yield q != null ? q.curPrice() : null; }
            };
        } catch (Exception e) { return null; }
    }

    private BigDecimal fetchHistoricalPrice(String code, Market market) {
        try {
            return switch (market) {
                case US -> { var bars = usKLine.fetch(code, 60);
                    yield !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null; }
                case HK -> { var bars = hkKLine.fetchHk(code, "6mo");
                    yield !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null; }
                default -> { var bars = baiduKLine.fetchRecent(code, 60);
                    yield !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null; }
            };
        } catch (Exception e) { return null; }
    }

    /** Generate LLM reflection on a past decision given the actual outcome. */
    private String generateReflection(DiagnosisMemory.PastEntry e,
                                       double raw, double alpha, int days) {
        try {
            String prompt = String.format("""
                You are a trading analyst reviewing your own past decision now that the outcome is known.
                Write exactly 2-4 sentences of plain prose (no bullets, no headers, no markdown).
                Cover: 1. Was the directional call correct? 2. Which part of the thesis held or failed?
                3. One concrete lesson for next time.

                Stock: %s | Decision: %s | Confidence: %d%%
                Outcome after %d days: raw %+.1f%%, alpha %+.1f%%
                Original reasoning: %s
                """, e.ticker(), e.decision(), e.confidence(), days, raw * 100, alpha * 100,
                e.reasoning() != null && e.reasoning().length() > 300
                    ? e.reasoning().substring(0, 300) + "..." : e.reasoning());
            JsonObject r = fastLlm.chatStructured("Output valid JSON: {\"reflection\":\"...\"}", prompt);
            return nv(r, "reflection", "反思生成失败");
        } catch (Exception ex) {
            return "反思生成失败: " + ex.getMessage();
        }
    }

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN, null); }

    /** Medium diagnosis: light + 1 round debate + PM. 12 nodes, ~3 min. */
    public DiagnosisResult diagnoseMedium(String ticker, Market market) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting MEDIUM diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, buildMediumGraph(), true);
    }

    /** Lightweight diagnosis: analysts + Manager only. 8 nodes, ~2 min. */
    public DiagnosisResult diagnoseLight(String ticker, Market market) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, buildLightGraph(), false);
    }

    /** Common graph execution + result building. */
    private DiagnosisResult runGraph(String code, Market market, Graph graph, boolean fullResult) {
        FlowDriver driver = FlowDriverDefault.builder()
            .container(this::resolveTask)
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        FlowEngine engine = FlowEngine.newInstance(driver);
        FlowContext ctx = FlowContext.of();
        ctx.put("code", code); ctx.put("market", market);

        if (memory != null) memory.getPending(code).ifPresent(pending -> {
            try { resolvePending(code, market, pending); } catch (Exception ex) {}
        });

        engine.eval(graph, ctx);
        var result = fullResult ? buildResult(code, ctx) : buildLightResult(code, ctx);
        if (memory != null && result != null) memory.markPending(code, result);
        return result;
    }

    /** Build medium graph: light + 1 debate round. 12 nodes. */
    private static Graph buildMediumGraph() {
        return Graph.create("stock-diagnosis-medium", spec -> {
            spec.addStart("s").linkAdd("collect");
            spec.addActivity("collect").task("@collect").linkAdd("fork");
            spec.addParallel("fork").linkAdd("market").linkAdd("fundamentals").linkAdd("sentiment")
                .linkAdd("news").linkAdd("policy").linkAdd("lockup").linkAdd("hotMoney");
            spec.addActivity("market").task("@market").linkAdd("join");
            spec.addActivity("fundamentals").task("@fundamentals").linkAdd("join");
            spec.addActivity("sentiment").task("@sentiment").linkAdd("join");
            spec.addActivity("news").task("@news").linkAdd("join");
            spec.addActivity("policy").task("@policy").linkAdd("join");
            spec.addActivity("lockup").task("@lockup").linkAdd("join");
            spec.addActivity("hotMoney").task("@hotMoney").linkAdd("join");
            spec.addParallel("join").linkAdd("qualityGate");
            spec.addActivity("qualityGate").task("@qualityGate").linkAdd("manager");
            spec.addActivity("manager").task("@manager").linkAdd("bull0");
            spec.addActivity("bull0").task("@bull0").linkAdd("bear0");
            spec.addActivity("bear0").task("@bear0").linkAdd("pm");
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });
    }

    /** Build a lightweight graph: collect → analysts → manager → pm. */
    private static Graph buildLightGraph() {
        return Graph.create("stock-diagnosis-light", spec -> {
            spec.addStart("s").linkAdd("collect");
            spec.addActivity("collect").task("@collect").linkAdd("fork");
            spec.addParallel("fork")
                .linkAdd("market").linkAdd("fundamentals").linkAdd("sentiment")
                .linkAdd("news").linkAdd("policy").linkAdd("lockup").linkAdd("hotMoney");
            spec.addActivity("market").task("@market").linkAdd("join");
            spec.addActivity("fundamentals").task("@fundamentals").linkAdd("join");
            spec.addActivity("sentiment").task("@sentiment").linkAdd("join");
            spec.addActivity("news").task("@news").linkAdd("join");
            spec.addActivity("policy").task("@policy").linkAdd("join");
            spec.addActivity("lockup").task("@lockup").linkAdd("join");
            spec.addActivity("hotMoney").task("@hotMoney").linkAdd("join");
            spec.addParallel("join").linkAdd("qualityGate");
            spec.addActivity("qualityGate").task("@qualityGate").linkAdd("manager");
            spec.addActivity("manager").task("@manager").linkAdd("pm");
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });
    }

    private DiagnosisResult buildLightResult(String code, FlowContext ctx) {
        Decision dec = switch (ctx.<String>getOrDefault("decision", "HOLD").toUpperCase()) {
            case "BUY" -> Decision.BUY; case "OVERWEIGHT" -> Decision.OVERWEIGHT;
            case "UNDERWEIGHT" -> Decision.UNDERWEIGHT; case "SELL" -> Decision.SELL;
            default -> Decision.HOLD;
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
            ctx.<String>getOrDefault("reasoning", ""), reports,
            "(浅度诊断 — 跳过辩论/投资计划/风险分析)",
            ctx.<String>getOrDefault("investmentPlan", ""),
            ctx.<String>getOrDefault("tradingPlan", ""), "", BigDecimal.ZERO);
    }
    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        long t0 = System.currentTimeMillis();
        LOG.info("Starting flow diagnosis for {} ({}) market={}", ticker, code, market);

        Graph graph = buildGraph();

        FlowDriver driver = FlowDriverDefault.builder()
            .container(this::resolveTask)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

        FlowEngine engine = FlowEngine.newInstance(driver);
        FlowContext ctx = FlowContext.of();
        ctx.put("code", code);
        ctx.put("market", market);
        if (listener != null) ctx.put("_listener", listener);

        if (eventBus != null) eventBus.publish(
            new AgentEvent.DiagnosisStarted(code, market.name()));

        // Phase B: resolve any prior pending decision (reflection on outcome)
        if (memory != null) {
            memory.getPending(code).ifPresent(pending -> {
                try { resolvePending(code, market, pending); }
                catch (Exception ex) { LOG.warn("Reflection resolve failed for {}: {}", code, ex.getMessage()); }
            });
        }

        engine.eval(graph, ctx);
        var result = buildResult(code, ctx);
        // Phase A: store current decision as pending for future reflection
        if (memory != null && result != null) {
            memory.markPending(code, result);
        }
        if (listener != null) {
            listener.onEvent(DiagnosisEvent.result(result));
        }
        long elapsed = System.currentTimeMillis() - t0;
        LOG.info("Diagnosis complete for {}: decision={} confidence={} position={}% elapsed={}ms",
            code, result.decision(), result.confidence(), result.position(), elapsed);

        // Publish completion event
        if (eventBus != null && result != null) {
            eventBus.publish(new AgentEvent.DiagnosisDone(
                code, market.name(), result.decision().name(),
                result.confidence() != null ? result.confidence().intValue() : 0,
                result.position() != null ? result.position().intValue() : 0));
        }
        return result;
    }

    /** Build the full DAG graph. */
    private static Graph buildGraph() {
        return Graph.create("stock-diagnosis", spec -> {
            // ── Collect ──────────────────────────────────────
            spec.addStart("s").linkAdd("collect");
            spec.addActivity("collect").task("@collect").linkAdd("fork");

            // ── 7 parallel analysts ──────────────────────────
            spec.addParallel("fork")
                .linkAdd("market").linkAdd("fundamentals").linkAdd("sentiment")
                .linkAdd("news").linkAdd("policy").linkAdd("lockup").linkAdd("hotMoney");
            spec.addActivity("market").task("@market").linkAdd("join");
            spec.addActivity("fundamentals").task("@fundamentals").linkAdd("join");
            spec.addActivity("sentiment").task("@sentiment").linkAdd("join");
            spec.addActivity("news").task("@news").linkAdd("join");
            spec.addActivity("policy").task("@policy").linkAdd("join");
            spec.addActivity("lockup").task("@lockup").linkAdd("join");
            spec.addActivity("hotMoney").task("@hotMoney").linkAdd("join");
            spec.addParallel("join").linkAdd("qualityGate");

            // ── Quality Gate ────────────────────────────────
            spec.addActivity("qualityGate").task("@qualityGate").linkAdd("manager");

            // ── Manager ─────────────────────────────────────
            spec.addActivity("manager").task("@manager").linkAdd("bull0");

            // ── Multi-round debate (3 rounds, hardwired) ────
            spec.addActivity("bull0").task("@bull0").linkAdd("bear0");
            spec.addActivity("bear0").task("@bear0").linkAdd("bull1");
            spec.addActivity("bull1").task("@bull1").linkAdd("bear1");
            spec.addActivity("bear1").task("@bear1").linkAdd("bull2");
            spec.addActivity("bull2").task("@bull2").linkAdd("bear2");
            spec.addActivity("bear2").task("@bear2").linkAdd("plan");

            // ── Investment plan + Trader ────────────────────
            spec.addActivity("plan").task("@plan").linkAdd("trader");
            spec.addActivity("trader").task("@trader").linkAdd("riskAgg0");

            // ── Three-way risk debate (cycling N rounds) ───
            // wired: trader → riskAgg0 → riskCon0 → riskNeu0 → riskAgg1 → riskCon1 → riskNeu1 → pm
            for (int r = 0; r < RISK_DEBATE_ROUNDS; r++) {
                String agg = "riskAgg" + r, con = "riskCon" + r, neu = "riskNeu" + r;
                spec.addActivity(agg).task("@riskAgg" + r).linkAdd(con);
                spec.addActivity(con).task("@riskCon" + r).linkAdd(neu);
                if (r < RISK_DEBATE_ROUNDS - 1) {
                    spec.addActivity(neu).task("@riskNeu" + r).linkAdd("riskAgg" + (r + 1));
                } else {
                    spec.addActivity(neu).task("@riskNeu" + r).linkAdd("pm");
                }
            }

            // ── Final PM ────────────────────────────────────
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });
    }

    // ── Token budgets per analyst role ───────────────────
    private static final Map<String, Integer> TOKEN_BUDGETS = Map.of(
        "market", 2048, "fundamentals", 2048,
        "sentiment", 1024, "news", 1024, "policy", 1024,
        "lockup", 1024, "hotMoney", 1024,
        "manager", 4096, "pm", 4096
    );

    // ── Task resolution ─────────────────────────────────────────

    private TaskComponent resolveTask(String name) {
        return switch (name) {
            case "collect"          -> this::collectData;
            case "market"           -> (c, n) -> runDataAnalyst("market", AnalystPrompt.MARKET_ANALYST,
                com.jujin.freeway.agent.data.model.DataCategory.MARKET, c);
            case "fundamentals"     -> (c, n) -> runDataAnalyst("fundamentals", AnalystPrompt.FUNDAMENTALS_ANALYST,
                com.jujin.freeway.agent.data.model.DataCategory.MARKET, c);
            case "sentiment"        -> (c, n) -> runNewsDataAnalyst("sentiment", AnalystPrompt.SENTIMENT_ANALYST, c);
            case "news"             -> (c, n) -> runNewsDataAnalyst("news", AnalystPrompt.NEWS_ANALYST, c);
            case "policy"           -> (c, n) -> runNewsDataAnalyst("policy", AnalystPrompt.POLICY_ANALYST, c);
            case "lockup"           -> (c, n) -> runNewsDataAnalyst("lockup", AnalystPrompt.LOCKUP_WATCHER, c);
            case "hotMoney"         -> (c, n) -> runNewsDataAnalyst("hotMoney", AnalystPrompt.HOT_MONEY_TRACKER, c);
            case "qualityGate"      -> this::qualityGate;
            case "manager"          -> this::synthesize;
            case "plan"             -> this::makePlan;
            case "trader"           -> this::trade;
            case "pm"               -> this::finalDecide;
            // Dynamic debate nodes: bull0, bear0, riskAgg0, riskCon0, riskNeu0, ...
            default -> {
                if (name.startsWith("bull")) {
                    int round = Integer.parseInt(name.substring(4));
                    yield (c, n) -> runDebateRound("bull", "bullish", round, c);
                } else if (name.startsWith("bear")) {
                    int round = Integer.parseInt(name.substring(4));
                    yield (c, n) -> runDebateRound("bear", "bearish", round, c);
                } else if (name.startsWith("riskAgg")) {
                    int round = Integer.parseInt(name.substring(7));
                    yield (c, n) -> runRiskDebateRound("aggressive", round, c);
                } else if (name.startsWith("riskCon")) {
                    int round = Integer.parseInt(name.substring(7));
                    yield (c, n) -> runRiskDebateRound("conservative", round, c);
                } else if (name.startsWith("riskNeu")) {
                    int round = Integer.parseInt(name.substring(7));
                    yield (c, n) -> runRiskDebateRound("neutral", round, c);
                }
                yield null;
            }
        };
    }

    // ── SSE labels ──────────────────────────────────────────────

    private static final Map<String, String> NODE_LABELS = Map.ofEntries(
        Map.entry("collect", "数据采集"), Map.entry("market", "技术分析"),
        Map.entry("fundamentals", "基本面分析"), Map.entry("sentiment", "情绪分析"),
        Map.entry("news", "新闻分析"), Map.entry("policy", "政策分析"),
        Map.entry("lockup", "解禁监控"), Map.entry("hotMoney", "游资追踪"),
        Map.entry("qualityGate", "数据质量门控"), Map.entry("manager", "研报综合"), Map.entry("plan", "投资计划"),
        Map.entry("trader", "交易方案"), Map.entry("pm", "最终决策")
    );
    private static final Map<String, Integer> NODE_PROGRESS = Map.ofEntries(
        Map.entry("collect", 5), Map.entry("market", 10), Map.entry("fundamentals", 16),
        Map.entry("sentiment", 22), Map.entry("news", 28), Map.entry("policy", 34),
        Map.entry("lockup", 40), Map.entry("hotMoney", 46), Map.entry("qualityGate", 50),
        Map.entry("manager", 56), Map.entry("plan", 64), Map.entry("trader", 72), Map.entry("pm", 95)
    );

    private String nodeLabel(String node) {
        String l = NODE_LABELS.get(node);
        if (l != null) return l;
        // Dynamic debate nodes
        if (node.startsWith("bull")) {
            int r = Integer.parseInt(node.substring(4)) + 1;
            return "多方辩论 R" + r;
        }
        if (node.startsWith("bear")) {
            int r = Integer.parseInt(node.substring(4)) + 1;
            return "空方辩论 R" + r;
        }
        if (node.startsWith("riskAgg")) {
            int r = Integer.parseInt(node.substring(7)) + 1;
            return "激进风险 R" + r;
        }
        if (node.startsWith("riskCon")) {
            int r = Integer.parseInt(node.substring(7)) + 1;
            return "保守风险 R" + r;
        }
        if (node.startsWith("riskNeu")) {
            int r = Integer.parseInt(node.substring(7)) + 1;
            return "中性风险 R" + r;
        }
        return node;
    }

    private void emit(FlowContext ctx, String node, String status, String message) {
        DiagnosisEvent.Listener l = ctx.getAs("_listener");
        if (l == null) return;
        String label = nodeLabel(node);
        int progress = NODE_PROGRESS.getOrDefault(node, 60);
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

    // ═══════════════════════════════════════════════════════════════
    // Collect
    // ═══════════════════════════════════════════════════════════════

    private void collectData(FlowContext ctx, Node node) {
        emit(ctx, "collect", "start", "");
        String code = ctx.getAs("code");
        Market market = ctx.getAs("market");
        try {
            String name, dataCtx;
            if (market == Market.US) {
                var q = usQuote.fetch(code);
                name = q.name();
                List<UsKLineClient.UsKLine> bars;
                try { bars = usKLine.fetch(code); }
                catch (Exception e) {
                    LOG.warn("US K-line unavailable for {}: {}", code, e.getMessage());
                    bars = List.of();
                }
                var usCtx = new StringBuilder()
                    .append("美股: ").append(name).append(" (").append(code).append(")\n")
                    .append("日期: ").append(LocalDate.now()).append("\n\n")
                    .append("现价(USD): ").append(q.curPrice()).append("\n")
                    .append("昨收: ").append(q.lastClose()).append("\n");
                if (q.pe() != null) usCtx.append("PE: ").append(q.pe()).append("\n");
                if (q.pb() != null) usCtx.append("PB: ").append(q.pb()).append("\n");
                if (q.eps() != null) usCtx.append("EPS: ").append(q.eps()).append("\n");
                if (q.marketCap() != null) usCtx.append("市值(亿USD): ").append(q.marketCap()).append("\n");
                if (q.high52w() != null) usCtx.append("52周高: ").append(q.high52w()).append("\n");
                if (q.low52w() != null) usCtx.append("52周低: ").append(q.low52w()).append("\n");
                if (q.changePct() != null) usCtx.append("涨跌幅: ").append(q.changePct()).append("%\n");
                usCtx.append("\n最近60日K线(日期,开,高,低,收,量):\n")
                    .append(formatUsBars(bars));
                dataCtx = usCtx.toString();
                ctx.put("bars", bars);
            } else if (market == Market.HK) {
                var q = hkQuote.fetch(code);
                name = q.name();
                List<HkKLineClient.HkKLine> bars;
                try { bars = hkKLine.fetchHk(code, "1y"); }
                catch (Exception e) {
                    LOG.warn("HK K-line unavailable for {} (Yahoo blocked): {}", code, e.getMessage());
                    bars = List.of();
                }
                var hkCtx = new StringBuilder()
                    .append("港股: ").append(name).append(" (").append(code).append(")\n")
                    .append("日期: ").append(LocalDate.now()).append("\n\n")
                    .append("现价(HKD): ").append(q.curPrice()).append("\n")
                    .append("昨收: ").append(q.lastClose()).append("\n");
                if (q.pe() != null) hkCtx.append("PE: ").append(q.pe()).append("\n");
                if (q.pb() != null) hkCtx.append("PB: ").append(q.pb()).append("\n");
                if (q.marketCap() != null) hkCtx.append("市值(亿HKD): ").append(q.marketCap()).append("\n");
                if (q.high52w() != null) hkCtx.append("52周高: ").append(q.high52w()).append("\n");
                if (q.low52w() != null) hkCtx.append("52周低: ").append(q.low52w()).append("\n");
                if (q.changePct() != null) hkCtx.append("涨跌幅: ").append(q.changePct()).append("%\n");
                if (q.amount() != null) hkCtx.append("成交额(HKD): ").append(q.amount()).append("\n");
                hkCtx.append("\nK线数据(日期,开,高,低,收,量):\n")
                    .append(formatHkBars(bars));
                dataCtx = hkCtx.toString();
                ctx.put("bars", bars);
            } else {
                GlobalQuote q = quoteService.snapshot(code);
                name = q.name();
                // Use H2 DB K-line (faster, consistent with backtest)
                List<MootdxClient.KLineEntry> bars = klineRepo.query(code,
                    LocalDate.now().minusDays(60), LocalDate.now());
                var cnCtx = new StringBuilder()
                    .append("股票: ").append(name).append(" (").append(code).append(")\n")
                    .append("日期: ").append(LocalDate.now()).append("\n\n")
                    .append("现价: ").append(q.curPrice()).append("\n");
                if (q.pe() != null) cnCtx.append("PE(TTM): ").append(q.pe()).append("\n");
                if (q.pb() != null) cnCtx.append("PB: ").append(q.pb()).append("\n");
                if (q.totalValue() != null) cnCtx.append("总市值(亿): ").append(q.totalValue()).append("\n");
                cnCtx.append("\n最近60日K线(日期,开,高,低,收,量):\n")
                    .append(formatKLineEntries(bars));
                dataCtx = cnCtx.toString();
                ctx.put("bars", bars);
            }
            ctx.put("name", name);
            ctx.put("dataContext", dataCtx);
            ctx.put("collectSentiment", "neutral");
            try {
                var articles = newsClient.fetch(code, name, market);
                ctx.put("newsText", NewsClient.formatArticles(articles));
                LOG.info("Fetched {} news articles for {}", articles.size(), code);
            } catch (Exception e) {
                ctx.put("newsText", "暂无相关新闻。");
            }
            // Fetch financial statements for all markets
            try {
                var fins = fundamentalsClient.fetch(code, market);
                ctx.put("finData", FundamentalsClient.format(fins));
            } catch (Exception e) { ctx.put("finData", ""); }

            if (market == Market.CN) {
                try {
                    var hotStocks = signalDataClient.fetchHotStocks();
                    ctx.put("hotStocksData", SignalDataClient.formatHotStocks(hotStocks));
                } catch (Exception e) { ctx.put("hotStocksData", ""); }
                try {
                    var indRank = signalDataClient.fetchIndustryRanking();
                    ctx.put("industryRanking", SignalDataClient.formatIndustryRanking(indRank));
                } catch (Exception e) { ctx.put("industryRanking", ""); }
                try {
                    var guba = newsClient.fetchGuba(code, name);
                    ctx.put("gubaData", NewsClient.formatGuba(guba));
                } catch (Exception e) { ctx.put("gubaData", ""); }
                try {
                    var ff = fundFlowClient.fetch(code);
                    var nb = fundFlowClient.fetchNorthboundNet();
                    ctx.put("fundFlowData", FundFlowClient.format(ff, nb));
                } catch (Exception e) {
                    ctx.put("fundFlowData", "资金流向数据暂不可用。");
                }
                // P3: Dragon Tiger Board + Consensus + Concept blocks
                try {
                    var lhb = signalDataClient.fetchDragonTigerBoard(code, 30);
                    ctx.put("dragonTigerData", SignalDataClient.formatDragonTiger(lhb));
                } catch (Exception e) { ctx.put("dragonTigerData", ""); }
                try {
                    var eps = signalDataClient.fetchConsensus(code);
                    ctx.put("consensusData", SignalDataClient.formatConsensus(eps));
                } catch (Exception e) { ctx.put("consensusData", ""); }
                try {
                    var blocks = signalDataClient.fetchConceptBlocks(code);
                    ctx.put("conceptData", SignalDataClient.formatBlocks(blocks));
                } catch (Exception e) { ctx.put("conceptData", ""); }
                // Enrich dataContext with signal data for analysts
                StringBuilder enriched = new StringBuilder(dataCtx);
                String sig = ctx.getAs("consensusData");
                if (sig != null && !sig.isBlank()) enriched.append("\n").append(sig);
                sig = ctx.getAs("dragonTigerData");
                if (sig != null && !sig.isBlank()) enriched.append("\n").append(sig);
                sig = ctx.getAs("conceptData");
                if (sig != null && !sig.isBlank()) enriched.append("\n").append(sig);
                sig = ctx.getAs("industryRanking");
                if (sig != null && !sig.isBlank()) enriched.append("\n").append(sig);
                sig = ctx.getAs("finData");
                if (sig != null && !sig.isBlank()) enriched.append("\n").append(sig);
                dataCtx = enriched.toString();
            }
            // Token budget: truncate news if context exceeds model limits
            String newsText = ctx.getAs("newsText");
            int ctxTokens = TokenCounter.estimate(dataCtx + (newsText != null ? newsText : ""));
            if (ctxTokens > TokenCounter.DEFAULT_MAX_TOKENS / 3) {
                String truncated = TokenCounter.truncateNews(newsText, TokenCounter.MAX_NEWS_CHARS);
                ctx.put("newsText", truncated);
                LOG.info("Token budget: truncated news {}→{} chars (~{} tokens)",
                    newsText != null ? newsText.length() : 0, truncated.length(), ctxTokens);
                newsText = truncated;
            }
            // Data freshness check (KLineBar interface)
            int barCount = 0;
            Object b = ctx.getAs("bars");
            LocalDate lastBarDate = null;
            if (b instanceof List<?> bl && !bl.isEmpty()) {
                barCount = bl.size();
                var last = bl.get(barCount - 1);
                if (last instanceof KLineBar lb) lastBarDate = lb.date();
            }
            boolean stale = lastBarDate != null && lastBarDate.isBefore(LocalDate.now().minusDays(1));
            if (stale) LOG.warn("K-line data is stale: latest={}, today={}", lastBarDate, LocalDate.now());

            // Compute risk metrics from K-line data
            if (b instanceof List<?> bl2 && !bl2.isEmpty() && bl2.get(0) instanceof KLineBar) {
                @SuppressWarnings("unchecked")
                var kbars = (List<KLineBar>) bl2;
                var closes = new ArrayList<java.math.BigDecimal>();
                for (var kb : kbars) closes.add(kb.close());
                var risk = com.jujin.freeway.agent.data.indicator.RiskMetrics.compute(closes);
                ctx.put("riskMetrics", com.jujin.freeway.agent.data.indicator.RiskMetrics.format(risk));
            }
            String newsPreview = "";
            if (newsText != null && !newsText.isBlank()) {
                newsPreview = newsText.length() > 400 ? newsText.substring(0, 400) + "..." : newsText;
            }
            ctx.put("collectSummary", name + " | K线: " + barCount + " 条\n" + newsPreview);

            // P3 dual-write: also fetch via new DataSource (for analyst migration)
            var allItems = new ArrayList<com.jujin.freeway.agent.data.model.DataItem>();
            for (var topic : com.jujin.freeway.agent.data.model.DataTopic.values()) {
                try { allItems.addAll(dataSource.fetch(topic, code, market)); } catch (Exception ignored) {}
            }
            ctx.put("dataItems", allItems);
            LOG.info("DataSource fetched {} items across {} topics", allItems.size(),
                java.util.Arrays.stream(com.jujin.freeway.agent.data.model.DataTopic.values())
                    .filter(t -> !dataSource.fetch(t, code, market).isEmpty()).count());

            emit(ctx, "collect", "done", "");
        } catch (Exception e) {
            LOG.error("Data collection failed for {}", code, e);
            emit(ctx, "collect", "error", e.getMessage());
            ctx.stop();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 7 Analysts
    // ═══════════════════════════════════════════════════════════════

    /** New analyst that reads from DataItems (filtered by category). */
    @SuppressWarnings("unchecked")
    private void runDataAnalyst(String role, String prompt,
                                 com.jujin.freeway.agent.data.model.DataCategory category,
                                 FlowContext ctx) {
        emit(ctx, role, "start", "");
        // Build context from DataItems
        List<com.jujin.freeway.agent.data.model.DataItem> all =
            (List<com.jujin.freeway.agent.data.model.DataItem>) ctx.getAs("dataItems");
        String context;
        if (all != null && !all.isEmpty()) {
            context = all.stream()
                .filter(i -> i.category() == category)
                .map(com.jujin.freeway.agent.data.model.DataItem::toFormattedText)
                .collect(java.util.stream.Collectors.joining("\n\n"));
        } else {
            // Fallback to legacy dataContext
            context = ctx.<String>getAs("dataContext");
        }
        JsonObject r = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try { r = fastLlm.chatStructured(prompt, context); break; }
            catch (Exception e) {
                if (attempt == 0) LOG.warn("{} analyst attempt 1 failed, retrying", role);
                else LOG.error("{} analyst failed after retry", role, e);
            }
        }
        if (r != null) {
            ctx.put(role + "Summary", nv(r, "summary", "无分析"));
            ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
            emit(ctx, role, "done", "");
        } else {
            ctx.put(role + "Summary", "分析失败(重试后仍失败)");
            ctx.put(role + "Sentiment", "neutral");
            emit(ctx, role, "error", "retry exhausted");
        }
    }

    private void runAnalyst(String role, String prompt, FlowContext ctx) {
        emit(ctx, role, "start", "");
        JsonObject r = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                r = fastLlm.chatStructured(prompt, ctx.<String>getAs("dataContext"));
                break;
            } catch (Exception e) {
                if (attempt == 0) LOG.warn("{} analyst attempt 1 failed, retrying: {}", role, e.getMessage());
                else LOG.error("{} analyst failed after retry", role, e);
            }
        }
        if (r != null) {
            ctx.put(role + "Summary", nv(r, "summary", "无分析"));
            ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
            emit(ctx, role, "done", "");
        } else {
            ctx.put(role + "Summary", "分析失败(重试后仍失败)");
            ctx.put(role + "Sentiment", "neutral");
            emit(ctx, role, "error", "retry exhausted");
        }
    }

    private static final List<Tool> ANALYST_TOOLS = List.of(
        new Tool("searchNews", "Search supplementary financial news.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query in Chinese")),
                "required", List.of("query")))
    );

    /** News analyst reading from DataItems with credibility metadata. */
    @SuppressWarnings("unchecked")
    private void runNewsDataAnalyst(String role, String prompt, FlowContext ctx) {
        emit(ctx, role, "start", "");
        Market market = ctx.getAs("market");
        var all = (List<com.jujin.freeway.agent.data.model.DataItem>) ctx.getAs("dataItems");
        String context;
        if (all != null && !all.isEmpty()) {
            // Select categories per role
            var cats = switch (role) {
                case "sentiment" -> java.util.Set.of(
                    com.jujin.freeway.agent.data.model.DataCategory.NEWS,
                    com.jujin.freeway.agent.data.model.DataCategory.SENTIMENT);
                case "news" -> java.util.Set.of(
                    com.jujin.freeway.agent.data.model.DataCategory.NEWS);
                case "policy" -> java.util.Set.of(
                    com.jujin.freeway.agent.data.model.DataCategory.NEWS,
                    com.jujin.freeway.agent.data.model.DataCategory.CONTEXT);
                case "lockup" -> java.util.Set.of(
                    com.jujin.freeway.agent.data.model.DataCategory.NEWS);
                case "hotMoney" -> java.util.Set.of(
                    com.jujin.freeway.agent.data.model.DataCategory.FLOW,
                    com.jujin.freeway.agent.data.model.DataCategory.NEWS,
                    com.jujin.freeway.agent.data.model.DataCategory.CONTEXT);
                default -> java.util.Set.of(com.jujin.freeway.agent.data.model.DataCategory.values());
            };
            // Sort by credibility (highest first) so analysts see most reliable data first
            var items = all.stream()
                .filter(i -> cats.contains(i.category()))
                .sorted(java.util.Comparator.comparingInt(
                    com.jujin.freeway.agent.data.model.DataItem::credibility).reversed())
                .toList();
            context = items.stream()
                .map(com.jujin.freeway.agent.data.model.DataItem::toFormattedText)
                .collect(java.util.stream.Collectors.joining("\n\n"));
            // Role-specific hint (same as old runNewsAnalyst)
            String hint = switch (role) {
                case "sentiment" -> "\n\n[你的任务是分析市场情绪和散户舆论走向。注意社区帖子的可信度较低，仅供参考情绪倾向]";
                case "news"      -> "\n\n[你的任务是分类新闻事件为利好/利空/中性，评估影响]";
                case "policy"    -> "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响]";
                case "lockup"    -> "\n\n[你的任务是关注解禁、减持、大股东动向相关风险]";
                case "hotMoney"  -> "\n\n[你的任务是分析资金流向、游资动向和成交量异常]";
                default          -> "";
            };
            context += hint;
        } else {
            // Fallback to legacy
            String newsText = ctx.getAs("newsText");
            context = (newsText != null && !newsText.isBlank()) ? newsText : "暂无相关新闻。";
        }
        JsonObject r = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                r = fastLlm.chatWithTools(prompt, context, ANALYST_TOOLS,
                    (toolName, args) -> {
                        if ("searchNews".equals(toolName)) {
                            var q = args.getString("query");
                            if (q == null) return "Error: query required";
                            var results = newsClient.search(q, market);
                            return NewsClient.formatArticles(results);
                        }
                        return "Unknown tool";
                    }, 1);
                break;
            } catch (Exception e) {
                if (attempt == 0) LOG.warn("{} analyst attempt 1 failed, retrying", role);
                else LOG.warn("{} analyst failed after retry", role, e);
            }
        }
        if (r != null) {
            ctx.put(role + "Summary", nv(r, "summary", "无" + role + "分析"));
            ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
            emit(ctx, role, "done", "");
        } else {
            ctx.put(role + "Summary", role + "分析暂不可用(重试后仍失败)");
            ctx.put(role + "Sentiment", "neutral");
            emit(ctx, role, "error", "retry exhausted");
        }
    }

    private void runNewsAnalyst(String role, String prompt, FlowContext ctx) {
        emit(ctx, role, "start", "");
        String code = ctx.getAs("code");
        Market market = ctx.getAs("market");
        try {
            String newsText = ctx.getAs("newsText");
            if (newsText == null || newsText.isBlank()) newsText = "暂无相关新闻。";
            String hint = switch (role) {
                case "sentiment" -> "\n\n[你的任务是分析市场情绪和散户舆论走向]";
                case "news"      -> "\n\n[你的任务是分类新闻事件为利好/利空/中性，评估影响]";
                case "policy"    -> "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响]";
                case "lockup"    -> "\n\n[你的任务是关注解禁、减持、大股东动向相关风险]";
                case "hotMoney"  -> "\n\n[你的任务是分析资金流向、游资动向和成交量异常]";
                default          -> "";
            };
            newsText += hint;
            if ("sentiment".equals(role)) {
                String guba = ctx.getAs("gubaData");
                if (guba != null && !guba.isBlank()) newsText += "\n\n" + guba;
            }
            if (market == Market.CN && ("policy".equals(role) || "hotMoney".equals(role))) {
                String ir = ctx.getAs("industryRanking");
                if (ir != null && !ir.isBlank()) newsText += "\n\n" + ir;
            }
            if ("hotMoney".equals(role) && market == Market.CN) {
                String hs = ctx.getAs("hotStocksData");
                if (hs != null && !hs.isBlank()) newsText += "\n\n" + hs;
                String ff = ctx.getAs("fundFlowData");
                if (ff != null && !ff.isBlank()) newsText += "\n\n" + ff;
                String lhb = ctx.getAs("dragonTigerData");
                if (lhb != null && !lhb.isBlank()) newsText += "\n\n" + lhb;
                String cb = ctx.getAs("conceptData");
                if (cb != null && !cb.isBlank()) newsText += "\n\n" + cb;
            }
            if ("fundamentals".equals(role)) {
                String fin = ctx.getAs("finData");
                if (fin != null && !fin.isBlank()) newsText += "\n\n" + fin;
                if (market == Market.CN) {
                    String eps = ctx.getAs("consensusData");
                    if (eps != null && !eps.isBlank()) newsText += "\n\n" + eps;
                }
            }

            LlmClient.ToolExecutor executor = (toolName, args) -> {
                if ("searchNews".equals(toolName)) {
                    String q = args.getString("query");
                    if (q == null) return "Error: query required";
                    var results = newsClient.search(q, market);
                    return NewsClient.formatArticles(results);
                }
                return "Unknown tool";
            };
            JsonObject r = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    r = fastLlm.chatWithTools(prompt, newsText, ANALYST_TOOLS, executor, 1);
                    break;
                } catch (Exception e) {
                    if (attempt == 0) LOG.warn("{} analyst attempt 1 failed, retrying: {}", role, e.getMessage());
                    else LOG.warn("{} analyst failed after retry for {}: {}", role, code, e.getMessage());
                }
            }
            if (r != null) {
                ctx.put(role + "Summary", nv(r, "summary", "无" + role + "分析"));
                ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
                emit(ctx, role, "done", "");
            } else {
                ctx.put(role + "Summary", role + "分析暂不可用(重试后仍失败)");
                ctx.put(role + "Sentiment", "neutral");
                emit(ctx, role, "error", "retry exhausted");
            }
        } catch (Exception e) {
            LOG.warn("{} analysis setup failed for {}: {}", role, code, e.getMessage());
            ctx.put(role + "Summary", role + "分析暂不可用");
            ctx.put(role + "Sentiment", "neutral");
            emit(ctx, role, "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Quality Gate (P0)
    // ═══════════════════════════════════════════════════════════════

    private static final int MIN_REPORT_LENGTH = 200;
    private static final List<String> FAILURE_MARKERS = List.of(
        "无法获取", "I cannot retrieve", "I don't have access",
        "unable to fetch", "工具调用失败", "无分析", "分析失败", "暂不可用"
    );

    private void qualityGate(FlowContext ctx, Node node) {
        emit(ctx, "qualityGate", "start", "");
        String code = ctx.getAs("code");
        Market market = ctx.getAs("market");

        String[] roles = {"market","fundamentals","sentiment","news","policy","lockup","hotMoney"};
        String[] names = {"技术分析","基本面分析","情绪分析","新闻分析","政策分析","解禁监控","游资追踪"};

        StringBuilder hardSummary = new StringBuilder();
        int failCount = 0;
        int totalChars = 0;

        for (int i = 0; i < roles.length; i++) {
            String report = ctx.<String>getAs(roles[i] + "Summary");
            String reportText = report != null ? report : "";
            int len = reportText.length();
            totalChars += len;

            // Hard check 1: length
            boolean tooShort = len < MIN_REPORT_LENGTH;
            // Hard check 2: failure markers
            int markers = 0;
            for (String m : FAILURE_MARKERS) {
                if (reportText.contains(m)) markers++;
            }
            boolean hasFailures = markers > 0 && (len - markers * 20) < MIN_REPORT_LENGTH;

            String grade;
            if (len == 0) { grade = "F"; failCount++; }
            else if (hasFailures) { grade = "D"; failCount++; }
            else if (tooShort) { grade = "C"; }
            else if (markers > 0) { grade = "B"; }
            else { grade = "A"; }

            hardSummary.append("- ").append(names[i]).append(": [").append(grade).append("] ")
                .append(len).append(" chars");
            if (markers > 0) hardSummary.append(" (").append(markers).append(" failure markers)");
            hardSummary.append("\n");
        }

        // LLM review (skip if >3 reports failed)
        String llmReview = "";
        if (failCount < 4 && totalChars > 500) {
            try {
                StringBuilder reviewCtx = new StringBuilder();
                reviewCtx.append("审查以下7份分析师报告的数据质量，按A/B/C/D/F评级：\n\n");
                for (int i = 0; i < roles.length; i++) {
                    String r = ctx.<String>getAs(roles[i] + "Summary");
                    reviewCtx.append("### ").append(names[i]).append("\n");
                    reviewCtx.append(r != null && r.length() > 2000
                        ? r.substring(0, 2000) + "..." : r).append("\n\n");
                }
                JsonObject review = fastLlm.chatStructured("""
                    You are a data quality reviewer. Assess the 7 analyst reports below.
                    For each report, evaluate: data timeliness, missing items, overall credibility.
                    Output as JSON: {"summary":"<2-3 sentence overall assessment in Chinese>",
                    "overallGrade":"A|B|C|D|F","recommendation":"<advice for downstream consumers>"}
                    """,
                    reviewCtx.toString());
                llmReview = nv(review, "summary", "");
                if (llmReview.isBlank()) llmReview = nv(review, "recommendation", "");
            } catch (Exception e) {
                LOG.warn("Quality gate LLM review failed: {}", e.getMessage());
                llmReview = "(LLM 复审跳过)";
            }
        } else if (failCount >= 4) {
            llmReview = "(跳过 — " + failCount + "/7 报告未通过硬检查)";
        }

        String summary = "## 数据质量门控\n\n"
            + "**标的**: " + code + "\n\n"
            + "### 硬检查\n" + hardSummary + "\n"
            + "### LLM 复审\n" + (llmReview.isBlank() ? "(跳过)" : llmReview) + "\n";

        ctx.put("dataQualitySummary", summary);
        ctx.put("qualityGateSentiment", failCount == 0 ? "bullish" : failCount <= 2 ? "neutral" : "bearish");
        ctx.put("qualityGateSummary", (7 - failCount) + "/7 通过, " + totalChars + " chars");
        LOG.info("Quality gate: {}/7 reports passing, {} total chars", 7 - failCount, totalChars);
        emit(ctx, "qualityGate", "done", "");
    }

    // ═══════════════════════════════════════════════════════════════
    // Manager
    // ═══════════════════════════════════════════════════════════════

    private static final List<Tool> MANAGER_TOOLS = List.of(
        new Tool("searchNews", "Search financial news for specific topics.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query")),
                "required", List.of("query"))),
        new Tool("getFundFlow", "Get structured capital flow data (A-shares only).",
            Map.of("type", "object",
                "properties", Map.of("code", Map.of("type", "string", "description", "Stock code")),
                "required", List.of("code")))
    );

    private void synthesize(FlowContext ctx, Node node) {
        emit(ctx, "manager", "start", "");
        String code = ctx.getAs("code");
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
                if ("searchNews".equals(toolName)) {
                    var articles = newsClient.search(args.getString("query"), market);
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
                AnalystPrompt.RESEARCH_MANAGER, ctx2, MANAGER_TOOLS, executor, 3);
            String thesisText = nv(t, "thesis", ctx2);
            ctx.put("thesis", thesisText);
            ctx.put("managerSentiment", nv(t, "overallSentiment", "neutral"));
            ctx.put("managerSummary", thesisText);
            emit(ctx, "manager", "done", "");
        } catch (Exception e) {
            LOG.error("Manager failed", e);
            ctx.put("thesis", ctx2);
            emit(ctx, "manager", "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Multi-round Debate
    // ═══════════════════════════════════════════════════════════════

    private static final String[] REPORT_ROLES = {"market","fundamentals","sentiment","news","policy","lockup","hotMoney"};
    private static final String[] REPORT_NAMES = {"技术面","基本面","情绪","新闻","政策","解禁","游资"};

    /** Build raw analyst reports context (matching TradingAgents-astock: debaters read all 7 raw reports). */
    private String buildRawReportsContext(FlowContext ctx) {
        StringBuilder sb = new StringBuilder();
        String qGate = ctx.<String>getOrDefault("dataQualitySummary", "");
        if (!qGate.isBlank()) {
            sb.append("=== 数据质量评估 (低质量报告需降权使用) ===\n").append(qGate).append("\n\n");
        }
        sb.append("=== 7份原始分析师报告 ===\n");
        for (int i = 0; i < REPORT_ROLES.length; i++) {
            sb.append("### ").append(REPORT_NAMES[i]).append("分析师 ###\n");
            sb.append(ctx.<String>getOrDefault(REPORT_ROLES[i] + "Summary", "无")).append("\n\n");
        }
        return sb.toString();
    }

    private void runDebateRound(String role, String stance, int round, FlowContext ctx) {
        String nodeKey = role + round;
        emit(ctx, nodeKey, "start", "");
        String thesis = ctx.getAs("thesis");
        StringBuilder debateCtx = new StringBuilder();
        // Pass raw reports (P1: TradingAgents-astock alignment)
        debateCtx.append(buildRawReportsContext(ctx));
        debateCtx.append("\n=== 投资论点 ===\n").append(thesis);
        debateCtx.append("\n\n--- 辩论历史 ---\n");
        for (int r = 0; r <= round; r++) {
            String prevBull = ctx.<String>getAs("bull" + r + "Argument");
            String prevBear = ctx.<String>getAs("bear" + r + "Argument");
            if (r < round && prevBull != null) {
                debateCtx.append("\n第").append(r + 1).append("轮多方: ").append(prevBull).append("\n");
                debateCtx.append("第").append(r + 1).append("轮空方: ").append(prevBear).append("\n");
            }
        }
        if (round > 0) {
            debateCtx.append("\n⚠️ 这是第").append(round + 1)
                     .append("轮辩论。请基于前几轮的论点深入挖掘，提出新的视角。不要重复之前的观点。");
        }
        String prompt = String.format(AnalystPrompt.DEBATE_PROMPT, role, stance, debateCtx.toString(), role);
        try {
            JsonObject r = fastLlm.chatStructured("Output valid JSON.", prompt);
            ctx.put(nodeKey + "Argument", nv(r, "argument", ""));
            ctx.put(nodeKey + "Sentiment", stance.equals("bullish") ? "bullish" : "bearish");
            ctx.put(nodeKey + "Summary", nv(r, "argument", ""));
            emit(ctx, nodeKey, "done", "");
        } catch (Exception e) {
            LOG.error("{} debate failed", nodeKey, e);
            ctx.put(nodeKey + "Argument", role + "辩论失败");
            ctx.put(nodeKey + "Sentiment", "neutral");
            emit(ctx, nodeKey, "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 2: Investment Plan
    // ═══════════════════════════════════════════════════════════════

    private void makePlan(FlowContext ctx, Node node) {
        emit(ctx, "plan", "start", "");
        Market market = ctx.getAs("market");
        // Collect all debate arguments
        StringBuilder debate = new StringBuilder();
        debate.append("投资论点:\n").append(ctx.<String>getAs("thesis")).append("\n\n");
        debate.append("=== 多轮辩论 ===\n");
        for (int r = 0; r < DEBATE_ROUNDS; r++) {
            String ba = ctx.getAs("bull" + r + "Argument");
            String bea = ctx.getAs("bear" + r + "Argument");
            debate.append("\n第").append(r + 1).append("轮:\n");
            debate.append("多方: ").append(ba != null ? ba : "无").append("\n");
            debate.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
        try {
            JsonObject plan = deepLlm.chatStructured(
                AnalystPrompt.investmentPlan(market), debate.toString());
            String ip = nv(plan, "plan", "投资计划生成失败");
            ctx.put("investmentPlan", ip);
            ctx.put("planSummary", ip);
            ctx.put("planSentiment", nv(plan, "overallBias", "neutral"));
            ctx.put("entryRange", nv(plan, "entryRange", ""));
            ctx.put("stopLoss", nv(plan, "stopLoss", ""));
            ctx.put("target", nv(plan, "target", ""));
            ctx.put("horizon", nv(plan, "horizon", "中期"));
            emit(ctx, "plan", "done", "");
        } catch (Exception e) {
            LOG.error("Plan generation failed", e);
            ctx.put("investmentPlan", "投资计划生成失败: " + e.getMessage());
            emit(ctx, "plan", "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 2: Trader
    // ═══════════════════════════════════════════════════════════════

    private void trade(FlowContext ctx, Node node) {
        emit(ctx, "trader", "start", "");
        Market market = ctx.getAs("market");
        String planCtx = ctx.getAs("investmentPlan");
        if (planCtx == null) planCtx = ctx.getAs("thesis");
        try {
            JsonObject tr = fastLlm.chatStructured(AnalystPrompt.trader(market), planCtx);
            String tp = nv(tr, "strategy", "交易方案生成失败");
            ctx.put("tradingPlan", tp);
            ctx.put("traderSentiment", "neutral");
            ctx.put("traderSummary", tp);
            ctx.put("entryMethod", nv(tr, "entryMethod", "分批"));
            ctx.put("maxPosition", nv(tr, "maxPosition", ""));
            emit(ctx, "trader", "done", "");
        } catch (Exception e) {
            LOG.error("Trader failed", e);
            ctx.put("tradingPlan", "交易方案生成失败: " + e.getMessage());
            emit(ctx, "trader", "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 3: Three-way Risk Debate (cycling)
    // ═══════════════════════════════════════════════════════════════

    private void runRiskDebateRound(String stance, int round, FlowContext ctx) {
        // DAG node name: riskAgg0, riskCon1, riskNeu0, etc.
        String dagNode = switch (stance) {
            case "aggressive" -> "riskAgg";
            case "conservative" -> "riskCon";
            default -> "riskNeu";
        } + round;
        String ctxKey = "risk" + stance.substring(0, 1).toUpperCase() + stance.substring(1) + round;
        emit(ctx, dagNode, "start", "");
        Market market = ctx.getAs("market");
        // Build context: plan + trading + previous risk arguments
        StringBuilder input = new StringBuilder();
        input.append("投资计划:\n").append(ctx.<String>getOrDefault("investmentPlan", "")).append("\n\n");
        input.append("交易方案:\n").append(ctx.<String>getOrDefault("tradingPlan", "")).append("\n\n");
        // Add raw analyst reports for evidence-based debate
        input.append(buildRawReportsContext(ctx));
        // Add previous round arguments
        input.append("\n--- 风险辩论历史 ---\n");
        for (int r = 0; r < RISK_DEBATE_ROUNDS; r++) {
            String prevAgg = ctx.<String>getAs("riskAggressive" + r + "Argument");
            String prevCon = ctx.<String>getAs("riskConservative" + r + "Argument");
            String prevNeu = ctx.<String>getAs("riskNeutral" + r + "Argument");
            if (r < round || (r == round && !stance.equals("aggressive"))) {
                if (prevAgg != null) input.append("激进 R").append(r+1).append(": ").append(prevAgg).append("\n");
                if (prevCon != null) input.append("保守 R").append(r+1).append(": ").append(prevCon).append("\n");
                if (prevNeu != null) input.append("中性 R").append(r+1).append(": ").append(prevNeu).append("\n");
            }
        }
        if (round > 0) {
            input.append("\n⚠️ 第").append(round + 1).append("轮风险辩论，请基于前几轮深化分析。");
        }
        try {
            JsonObject r = fastLlm.chatStructured(
                AnalystPrompt.riskDebater(stance, market), input.toString());
            String arg = nv(r, "argument", "");
            ctx.put(ctxKey + "Argument", arg);
            ctx.put(ctxKey + "Position", nv(r, "suggestedPosition", ""));
            ctx.put(dagNode + "Sentiment", stance.equals("aggressive") ? "bullish"
                : stance.equals("conservative") ? "bearish" : "neutral");
            ctx.put(dagNode + "Summary", arg);
            emit(ctx, dagNode, "done", "");
        } catch (Exception e) {
            LOG.error("Risk debate {} R{} failed", stance, round, e);
            ctx.put(ctxKey + "Argument", stance + "风险分析R" + round + "失败");
            emit(ctx, dagNode, "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 4: Final PM with Position
    // ═══════════════════════════════════════════════════════════════

    private void finalDecide(FlowContext ctx, Node node) {
        emit(ctx, "pm", "start", "");
        Market market = ctx.getAs("market");
        // Collect ALL inputs
        StringBuilder full = new StringBuilder();
        full.append("=== 风险量化指标 ===\n")
            .append(ctx.<String>getOrDefault("riskMetrics", "")).append("\n");
        full.append("=== 投资论点 ===\n").append(ctx.<String>getAs("thesis")).append("\n\n");
        // Inject past context from memory (P2: TradingAgents-astock alignment)
        String code = ctx.getAs("code");
        if (memory != null) {
            String pastCtx = memory.getPastContextFull(code);
            if (!pastCtx.isBlank()) full.append(pastCtx).append("\n\n");
        }
        full.append("=== 投资计划 ===\n").append(ctx.<String>getOrDefault("investmentPlan", "")).append("\n\n");
        full.append("=== 交易方案 ===\n").append(ctx.<String>getOrDefault("tradingPlan", "")).append("\n\n");
        full.append("=== 风险辩论 (多轮) ===\n");
        for (int r = 0; r < RISK_DEBATE_ROUNDS; r++) {
            full.append("第").append(r + 1).append("轮:\n");
            full.append("  激进: ").append(ctx.<String>getOrDefault("riskAggressive" + r + "Argument", "")).append("\n");
            full.append("  保守: ").append(ctx.<String>getOrDefault("riskConservative" + r + "Argument", "")).append("\n");
            full.append("  中性: ").append(ctx.<String>getOrDefault("riskNeutral" + r + "Argument", "")).append("\n");
        }
        full.append("\n");
        full.append("=== 多轮辩论摘要 ===\n");
        for (int r = 0; r < DEBATE_ROUNDS; r++) {
            full.append("R").append(r + 1).append(" 多方: ")
                .append(ctx.<String>getOrDefault("bull" + r + "Argument", "")).append("\n");
        }
        try {
            String pmInput = full.toString();
            LOG.info("PM input context: {} chars, ~{} tokens",
                pmInput.length(), TokenCounter.estimate(pmInput));
            JsonObject d = deepLlm.chatStructured(
                AnalystPrompt.finalPortfolioManager(market), pmInput);
            String dec = nv(d, "decision", "HOLD").toUpperCase();
            String reason = nv(d, "reasoning", "");
            ctx.put("decision", dec);
            ctx.put("confidence", nv(d, "confidence", "50"));
            ctx.put("reasoning", reason);
            ctx.put("pmSentiment", "BUY".equals(dec) ? "bullish" : "SELL".equals(dec) ? "bearish" : "neutral");
            ctx.put("pmSummary", reason);
            ctx.put("position", nv(d, "position", "0"));
            emit(ctx, "pm", "done", "");
        } catch (Exception e) {
            LOG.error("PM failed", e);
            ctx.put("decision", "HOLD");
            ctx.put("confidence", "50");
            ctx.put("reasoning", "异常: " + e.getMessage());
            ctx.put("position", "0");
            emit(ctx, "pm", "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Result assembly
    // ═══════════════════════════════════════════════════════════════

    private DiagnosisResult buildResult(String code, FlowContext ctx) {
        Decision dec = switch (ctx.<String>getOrDefault("decision", "HOLD").toUpperCase()) {
            case "BUY" -> Decision.BUY;
            case "OVERWEIGHT" -> Decision.OVERWEIGHT;
            case "UNDERWEIGHT" -> Decision.UNDERWEIGHT;
            case "SELL" -> Decision.SELL;
            default -> Decision.HOLD;
        };
        List<AnalystReport> reports = new ArrayList<>();
        reports.add(new AnalystReport("market", ctx.getAs("marketSummary"), ctx.getAs("marketSentiment")));
        reports.add(new AnalystReport("fundamentals", ctx.getAs("fundamentalsSummary"), ctx.getAs("fundamentalsSentiment")));
        reports.add(new AnalystReport("sentiment", ctx.getAs("sentimentSummary"), ctx.getAs("sentimentSentiment")));
        reports.add(new AnalystReport("news", ctx.getAs("newsSummary"), ctx.getAs("newsSentiment")));
        reports.add(new AnalystReport("policy", ctx.getAs("policySummary"), ctx.getAs("policySentiment")));
        reports.add(new AnalystReport("lockup", ctx.getAs("lockupSummary"), ctx.getAs("lockupSentiment")));
        reports.add(new AnalystReport("hotMoney", ctx.getAs("hotMoneySummary"), ctx.getAs("hotMoneySentiment")));

        // Debate summary: aggregate all rounds
        StringBuilder debateAll = new StringBuilder();
        for (int r = 0; r < DEBATE_ROUNDS; r++) {
            debateAll.append("第").append(r + 1).append("轮:\n");
            debateAll.append("多方: ").append(ctx.<String>getOrDefault("bull" + r + "Argument", "")).append("\n");
            debateAll.append("空方: ").append(ctx.<String>getOrDefault("bear" + r + "Argument", "")).append("\n\n");
        }

        // Risk debate summary — aggregate all rounds
        StringBuilder riskSummary = new StringBuilder();
        for (int r = 0; r < RISK_DEBATE_ROUNDS; r++) {
            riskSummary.append("第").append(r + 1).append("轮:\n");
            riskSummary.append("激进: ").append(ctx.<String>getOrDefault("riskAggressive" + r + "Argument", "")).append("\n");
            riskSummary.append("保守: ").append(ctx.<String>getOrDefault("riskConservative" + r + "Argument", "")).append("\n");
            riskSummary.append("中性: ").append(ctx.<String>getOrDefault("riskNeutral" + r + "Argument", "")).append("\n\n");
        }

        return new DiagnosisResult(code, ctx.getAs("name"), LocalDate.now().toString(),
            dec, new BigDecimal(ctx.<String>getOrDefault("confidence", "50")),
            ctx.<String>getOrDefault("reasoning", ""),
            reports,
            debateAll.toString(),
            ctx.<String>getOrDefault("investmentPlan", ""),
            ctx.<String>getOrDefault("tradingPlan", ""),
            riskSummary.toString(),
            new BigDecimal(ctx.<String>getOrDefault("position", "0")));
    }

    // ── Helpers ───────────────────────────────────────────────────

    private static String formatUsBars(List<UsKLineClient.UsKLine> bars) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - n); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",").append(b.open()).append(",").append(b.high())
              .append(",").append(b.low()).append(",").append(b.close()).append(",").append(b.volume()).append("\n");
        }
        return sb.toString();
    }

    private static String formatHkBars(List<HkKLineClient.HkKLine> bars) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - n); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",").append(b.open()).append(",").append(b.high())
              .append(",").append(b.low()).append(",").append(b.close()).append(",").append(b.volume()).append("\n");
        }
        if (bars.isEmpty()) sb.append("(Yahoo K-line unavailable — using fundamental data only)\n");
        return sb.toString();
    }

    private static String formatKLineEntries(List<MootdxClient.KLineEntry> bars) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - n); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",").append(b.open()).append(",").append(b.high())
              .append(",").append(b.low()).append(",").append(b.close()).append(",").append(b.volume()).append("\n");
        }
        return sb.toString();
    }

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

    private static String nv(JsonObject obj, String key, String def) {
        if (obj == null) return def;
        String v = obj.getString(key);
        return v != null ? v : def;
    }
}
