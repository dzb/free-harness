package com.jujin.agent.analyst;

import com.jujin.agent.analyst.DiagnosisResult.AnalystReport;
import com.jujin.agent.analyst.DiagnosisResult.Decision;
import com.jujin.agent.data.DiagnosticContext;
import com.jujin.agent.data.MetricEvent;
import com.jujin.agent.analyst.debate.DebateBullBear;
import com.jujin.agent.analyst.debate.DebateSummarizer;
import com.jujin.agent.analyst.debate.DebateNeutral;
import com.jujin.agent.analyst.debate.Observer;
import com.jujin.agent.analyst.debate.DebateRisk;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.agent.data.client.TencentQuoteClient;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.agent.data.indicator.RiskMetrics;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import com.jujin.agent.analyst.dag.CompletenessGate;
import com.jujin.agent.analyst.dag.DiagnosisInterceptor;
import com.jujin.agent.analyst.dag.KEY;
import com.jujin.agent.analyst.dag.NodeOutput;
import com.jujin.agent.analyst.memory.DiagnosisMemory;
import com.jujin.agent.analyst.prompt.DiagnosisPrompts;
import com.jujin.agent.analyst.prompt.TokenCounter;
import com.jujin.agent.analyst.store.DiagnosisCheckpoint;
import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.analyst.AnalystRegistry;
import com.jujin.agent.analyst.DiagnosisEvent;
import com.jujin.agent.analyst.DiagnosisResult;
import com.jujin.agent.analyst.InvestStyleProfile;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.QualityGateService;
import com.jujin.agent.analyst.analyst.Analyst;
import com.jujin.agent.analyst.analyst.AnalystFundamentals;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.analyst.analyst.AnalystNews;
import com.jujin.agent.analyst.analyst.AnalystPolicy;
import com.jujin.agent.analyst.analyst.AnalystSentiment;
import com.jujin.agent.analyst.analyst.AssumptionExtractor;
import com.jujin.agent.analyst.analyst.CatalystHunter;
import com.jujin.agent.data.AgentEvent;
import com.jujin.agent.data.DataFeed;
import com.jujin.agent.data.service.DataService;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfo;
import com.jujin.agent.data.TickerNormalizer;
import com.jujin.agent.data.TickerResolver;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.analyst.analyst.AnalystFundamentals;
import com.jujin.agent.analyst.analyst.AnalystSentiment;
import com.jujin.agent.analyst.analyst.AnalystNews;
import com.jujin.agent.analyst.analyst.AnalystPolicy;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystPreSearch;
import com.jujin.agent.analyst.analyst.AssumptionExtractor;
import com.jujin.agent.analyst.analyst.CatalystHunter;

/**
 * Multi-market stock diagnosis as a freeway-flow DAG.
 *
 * <pre>
 * Collect → fork(PARALLEL) 7 analysts → join(PARALLEL) → QualityGate → Manager
 *   → Bull0 → Bear0 → Bull1 → Bear1 → Bull2 → Bear2  (3 rounds)
 *   → [DebateNeutral]  (configurable, evaluates debate quality)
 *   → Plan → Trader
 *   → riskAgg0 → riskCon0 → riskNeu0 → riskAgg1 → riskCon1 → riskNeu1  (N rounds)
 *   → PM(position + decision)
 * </pre>
 */
public final class AnalyseGraph {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyseGraph.class);
    private final LlmClient deepLlm;
    private final LlmClient thinkingLlm;
    private final InvestStyleProfile investStyle;
    private final DiagnosisMemory memory;
    private final KlineStore klineRepo;
    private final DataFeed dataFeed;
    private final EventBus eventBus;
    @Inject private LlmClient fastLlm;
    @Value("${DIAGNOSIS_DEBATE_ROUNDS:3}") private int debateRounds;
    @Value("${DIAGNOSIS_RISK_ROUNDS:2}") private int riskRounds;
    @Value("${DIAGNOSIS_DEBATE_COMPRESS:false}") private boolean debateCompress;
    String dagJson; // cached DAG JSON for freshness fingerprint
    // ── IoC field-injected sub-components ──────────────────────
    @Inject private AnalystMarket marketAnalyst;
    @Inject private AnalystFundamentals fundamentalsAnalyst;
    @Inject private AnalystSentiment sentimentAnalyst;
    @Inject private AnalystNews newsAnalyst;
    @Inject private AnalystPolicy policyAnalyst;
    @Inject private AnalystLockup lockupAnalyst;
    @Inject private AnalystHotMoney hotMoneyAnalyst;
    @Inject private ResearchManager researchManager;
    @Inject private DebateBullBear debateManager;
    @Inject private DebateRisk riskDebate;
    @Inject private DebateNeutral neutralDebate;
    @Inject private Observer observer;
    @Inject private AssumptionExtractor assumptionExtractor;
    @Inject private CatalystHunter catalystHunter;
    @Inject private QualityGateService qualityGateService;
    @Inject private CompletenessGate completenessGate;
    @Inject private LocalDataStore store;
    @Inject private TencentQuoteClient quoteClient;
    @Inject private DataService dataService;
    @Inject private FlowEngine engine;
    private volatile boolean engineReady;
    private volatile Graph cachedGraph;

    public AnalyseGraph(@Inject("deep") LlmClient deepLlm,
                        @Inject("thinking") LlmClient thinkingLlm,
                        @Inject DataFeed dataFeed,
                        @Inject DiagnosisMemory memory,
                        @Inject KlineStore klineRepo,
                        @Inject EventBus eventBus,
                        @Value("${AGENT_INVEST_STYLE:value}") String styleId) {
        this.deepLlm = deepLlm;
        this.thinkingLlm = thinkingLlm;
        this.dataFeed = dataFeed;
        this.memory = memory;
        this.klineRepo = klineRepo;
        this.eventBus = eventBus;
        this.investStyle = InvestStyleProfile.of(styleId);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: deferred reflection on prior decisions
    // ═══════════════════════════════════════════════════════════════

    /**
     * Resolve a pending decision: fetch current price vs decision-date price,
     * compute raw + alpha returns, generate LLM reflection, store in memory.
     * Public for manual reflection API (called from handler).
     */
    public void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending) {
        resolvePending(code, market, pending, pending.investStyle());
    }

    /** Resolve pending with explicit investStyle for reflection continuity. */
    public void resolvePending(String code, Market market, DiagnosisMemory.PastEntry pending,
                               String investStyle) {
        LocalDate decisionDate = LocalDate.parse(pending.date());
        final BigDecimal priceNow = fetchCurrentPrice(code, market);
        final BigDecimal priceThen = fetchPriceAtDate(code, market, decisionDate);
        if (priceNow == null || priceThen == null || priceThen.signum() == 0) return;

        double rawReturn = priceNow.subtract(priceThen)
            .divide(priceThen, 4, RoundingMode.HALF_UP).doubleValue();
        double alphaReturn = rawReturn - fetchBenchmarkReturn(market, decisionDate);
        int holdingDays = (int) ChronoUnit.DAYS.between(decisionDate, LocalDate.now());

        String style = investStyle != null ? investStyle : pending.investStyle();
        try {
            String reflection = generateReflection(pending, rawReturn, alphaReturn, holdingDays,
                memory != null ? memory.getLastReflection(code, style) : null, style);
            memory.resolve(code, style, new DiagnosisMemory.Outcome(rawReturn, alphaReturn, holdingDays, reflection));
            LOG.info("Reflection resolved for {}: raw={:+.1%}", code, rawReturn * 100);
        } catch (Exception e) {
            LOG.warn("Reflection generation failed for {}: {}", code, e.getMessage());
        }
    }

    private BigDecimal fetchCurrentPrice(String code, Market market) {
        try {
            var bars = klineRepo.query(code, market,
                    LocalDate.now().minusDays(5), LocalDate.now());
            return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
        } catch (Exception e) { return null; }
    }

    /** Fetch close price closest to (and on or before) the given date. */
    private BigDecimal fetchPriceAtDate(String code, Market market, LocalDate date) {
        try {
            var bars = klineRepo.query(code, market, date.minusDays(5), date.plusDays(1));
            return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
        } catch (Exception e) { return null; }
    }

    /** Market benchmark return over the same period. Falls back to 0 if benchmark data unavailable. */
    private double fetchBenchmarkReturn(Market market, LocalDate fromDate) {
        String benchCode = switch (market) {
            case US -> "SPY";
            case CN -> "000300";
            case HK -> "HSI";
        };
        try {
            BigDecimal thenPrice = fetchPriceAtDate(benchCode, market, fromDate);
            BigDecimal nowPrice = fetchCurrentPrice(benchCode, market);
            if (thenPrice == null || nowPrice == null || thenPrice.signum() == 0) return 0;
            return nowPrice.subtract(thenPrice).divide(thenPrice, 4, RoundingMode.HALF_UP).doubleValue();
        } catch (Exception e) {
            LOG.debug("Benchmark unavailable for {}: {}", market, e.getMessage());
            return 0;
        }
    }

    /** Resolve all pending memory entries (for automated batch reflection). */
    public void resolveAllPending() {
        if (memory == null) return;
        int count = 0;
        for (var entry : memory.listEntries()) {
            if (!entry.pending()) continue;
            try {
                Market market = entry.market() != null
                    ? Market.valueOf(entry.market()) : Market.CN;
                resolvePending(entry.ticker(), market, entry, entry.investStyle());
                count++;
            } catch (Exception e) {
                LOG.warn("Auto-reflect failed for {}: {}", entry.ticker(), e.getMessage());
            }
        }
        if (count > 0) LOG.info("Auto-reflect resolved {} pending entries", count);
    }

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN, null); }

    // ── StockIdentity 重载（Phase 5） ──────────────────────

    /** 使用 StockIdentity 运行诊断（简写 — CN 市场默认）。 */
    public DiagnosisResult diagnose(StockIdentity stock) {
        return diagnose(stock.code(), stock.market(), null);
    }

    /** 使用 StockIdentity 运行诊断并指定投资风格。 */
    public DiagnosisResult diagnose(StockIdentity stock, DiagnosisEvent.Listener listener,
                                     String investStyleOverride) {
        return diagnose(stock.code(), stock.market(), listener, investStyleOverride);
    }

    /** Lightweight diagnosis with StockIdentity. */
    public DiagnosisResult diagnoseLight(StockIdentity stock, DiagnosisEvent.Listener listener) {
        return diagnoseLight(stock.code(), stock.market(), listener);
    }

    /** Lightweight diagnosis: analysts + Manager + PM. */
    public DiagnosisResult diagnoseLight(String ticker, Market market) {
        return diagnoseLight(ticker, market, null);
    }

    /**
     * Lightweight diagnosis with SSE listener.
     */
    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener, String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, buildGraph(), "light", listener, investStyleOverride);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener) {
        return diagnoseLight(ticker, market, listener, null);
    }

    /** Common graph execution + result building. */
    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode) {
        return runGraph(code, market, graph, mode, null);
    }

    /** Register all DAG tasks as FlowMarker entries — engine resolves !markerName references. */
    private void ensureEngineReady() {
        if (engineReady) return;
        synchronized (this) {
            if (engineReady) return;
            engine.addInterceptor(new DiagnosisInterceptor());
            registerMarkers(engine);
            validateGraphMarkers(buildGraph(), engine);
            engineReady = true;
        }
    }

    /** Fail-fast: verify every !markerName in the graph has a registered handler. */
    private static void validateGraphMarkers(Graph graph, FlowEngine engine) {
        var known = engine.markerIndex().markers();  // 框架 1.3.8: knownMarkers → markers()（快照语义）
        var graphMarkers = new java.util.HashSet<String>();
        for (var node : graph.getNodes().values()) {
            var task = node.getTask();
            if (task != null && task.isMarkerRef())
                graphMarkers.addAll(task.getMarkerNames());
        }
        graphMarkers.removeAll(known);
        if (!graphMarkers.isEmpty())
            throw new IllegalStateException(
                "JSON graph references markers with no registered handler: " + graphMarkers
                + ". Check DIAGNOSIS_DEBATE_ROUNDS/DIAGNOSIS_RISK_ROUNDS vs graph definition.");
    }

    private void registerMarkers(FlowEngine engine) {
        var idx = engine.markerIndex();
        idx.register(this::collectData,            Set.of("core:collect"));
        idx.register(this::qualityGate,            Set.of("core:quality_gate"));
        idx.register((c, n) -> assumptionExtractor.extract(c), Set.of("core:assumptions"));
        idx.register((c, n) -> researchManager.synthesize(c),  Set.of("core:manager"));
        idx.register((c, n) -> catalystHunter.hunt(c),         Set.of("core:catalyst"));
        idx.register(this::makePlan,               Set.of("core:plan"));
        idx.register(this::trade,                  Set.of("core:trader"));
        idx.register((c, n) -> completenessGate.check(c), Set.of("core:completeness"));
        idx.register(this::finalDecide,            Set.of("core:pm"));
        idx.register((c, n) -> neutralDebate.evaluate(c, debateRounds), Set.of("core:neutral_debate"));
        idx.register((c, n) -> observer.observe(c, debateRounds),       Set.of("core:observer"));
        idx.register((c, n) -> marketAnalyst.analyze(c),        Set.of("analyst:market"));
        idx.register((c, n) -> fundamentalsAnalyst.analyze(c),  Set.of("analyst:fundamentals"));
        idx.register((c, n) -> sentimentAnalyst.analyze(c),     Set.of("analyst:sentiment"));
        idx.register((c, n) -> newsAnalyst.analyze(c),          Set.of("analyst:news"));
        idx.register((c, n) -> policyAnalyst.analyze(c),        Set.of("analyst:policy"));
        idx.register((c, n) -> lockupAnalyst.analyze(c),        Set.of("analyst:lockup"));
        idx.register((c, n) -> hotMoneyAnalyst.analyze(c),      Set.of("analyst:hot_money"));
        for (int r = 0; r < debateRounds; r++) {
            final int round = r;
            idx.register((c, n) -> debateManager.runDebateRound("bull", round, c), Set.of("debate:bull_" + round));
            idx.register((c, n) -> debateManager.runDebateRound("bear", round, c), Set.of("debate:bear_" + round));
        }
        for (int r = 0; r < riskRounds; r++) {
            final int round = r;
            idx.register((c, n) -> riskDebate.runRound("aggressive", round, c),   Set.of("risk:agg_" + round));
            idx.register((c, n) -> riskDebate.runRound("conservative", round, c), Set.of("risk:con_" + round));
            idx.register((c, n) -> riskDebate.runRound("neutral", round, c),      Set.of("risk:neu_" + round));
        }
    }

    public Graph buildGraph() {
        Graph g = cachedGraph;
        if (g != null) return g;
        try {
            dagJson = new String(getClass().getClassLoader()
                .getResourceAsStream("graphs/stock-diagnosis.json").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
            cachedGraph = com.jujin.freeway.flow.GraphSpec.fromText(dagJson).create();
            return cachedGraph;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to load diagnosis graph", e);
        }
    }

    /** Cached DAG JSON for freshness fingerprint. */
    public String getDagJson() { return dagJson; }
    /** Debate rounds for freshness fingerprint. */
    public int debateRounds() { return debateRounds; }
    /** Risk rounds for freshness fingerprint. */
    public int riskRounds() { return riskRounds; }

    // mode: "light" | "full"
    private DiagnosisResult buildResult(String code, FlowContext ctx, String mode) {
        boolean isLight = "light".equals(mode);
        boolean isFull = "full".equals(mode);

        Decision dec = switch (ctx.<String>getOrDefault(KEY.PM_DECISION, "HOLD").toUpperCase()) {
            case "BUY" -> Decision.BUY; case "OVERWEIGHT" -> Decision.OVERWEIGHT;
            case "UNDERWEIGHT" -> Decision.UNDERWEIGHT; case "SELL" -> Decision.SELL;
            default -> Decision.HOLD;
        };
        List<AnalystReport> reports = new ArrayList<>();
        for (var a : AnalystRegistry.ALL) {
            reports.add(new AnalystReport(a.role(),
                NodeOutput.output(ctx, a.role()),
                NodeOutput.sentiment(ctx, a.role()),
                NodeOutput.confidence(ctx, a.role())));
        }

        String debateText = buildDebateText(ctx, !isLight);
        String riskSummary = buildRiskSummary(ctx, isFull);
        String plan = ctx.<String>getOrDefault(KEY.INVESTMENT_PLAN, "");
        String trader = ctx.<String>getOrDefault(KEY.TRADER_PLAN, "");
        String posStr = ctx.<String>getOrDefault(KEY.PM_POSITION, "0");
        BigDecimal pos = posStr != null && !posStr.isBlank()
            ? new BigDecimal(posStr) : BigDecimal.ZERO;

        return new DiagnosisResult(code, ctx.getAs(KEY.NAME), LocalDate.now().toString(),
            dec, new BigDecimal(ctx.<String>getOrDefault(KEY.PM_CONFIDENCE, "50")),
            ctx.<String>getOrDefault(KEY.PM_REASONING, ""),
            reports, debateText, plan, trader, riskSummary, pos,
            ctx.<StockInfo>getAs(KEY.STOCK_INFO));
    }
    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    /** Run diagnosis as-of a historical date (for backtest). */
    public DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting backtest diagnosis for {} ({}) as-of {}", ticker, code, backtestDate);
        ensureEngineReady();
        FlowContext ctx = FlowContext.of();
        ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market); ctx.put(KEY.MODE, "full");
        ctx.put(KEY.BACKTEST_DATE, backtestDate);
        ctx.put(KEY.INVEST_STYLE_CTX, investStyle.toContext());
        ctx.put(KEY.INVEST_STYLE_ID, investStyle.id());
        engine.eval(buildGraph(), ctx);
        DiagnosisCheckpoint.clear(code, market);
        return buildResult(code, ctx, "full");
    }

    private String buildSynthesisContext(FlowContext ctx) {
        StringBuilder synth = new StringBuilder();
        appendContext(synth, DebateNeutral.buildContext(ctx));
        appendContext(synth, Observer.buildContext(ctx));
        return synth.toString();
    }

    private String buildDebateText(FlowContext ctx, boolean includeRounds) {
        String synth = buildSynthesisContext(ctx);
        if (!includeRounds) return synth + "(浅度诊断)";
        StringBuilder debate = new StringBuilder(synth);
        for (int r = 0; r < debateRounds; r++) {
            String ba = ctx.<String>getAs(KEY.debate_argument("bull", r));
            String bea = ctx.<String>getAs(KEY.debate_argument("bear", r));
            if (ba != null || bea != null) {
                debate.append("第").append(r + 1).append("轮:\n");
                debate.append("多方: ").append(ba).append("\n");
                debate.append("空方: ").append(bea != null ? bea : "无").append("\n\n");
            }
        }
        return debate.length() > synth.length() ? debate.toString() : synth + "(浅度诊断)";
    }

    private String buildRiskSummary(FlowContext ctx, boolean includeRounds) {
        if (!includeRounds) return "";
        StringBuilder riskSummary = new StringBuilder();
        for (int r = 0; r < riskRounds; r++) {
            riskSummary.append("第").append(r + 1).append("轮:\n");
            riskSummary.append("激进: ").append(ctx.<String>getOrDefault(KEY.risk_argument("aggressive", r), "")).append("\n");
            riskSummary.append("保守: ").append(ctx.<String>getOrDefault(KEY.risk_argument("conservative", r), "")).append("\n");
            riskSummary.append("中性: ").append(ctx.<String>getOrDefault(KEY.risk_argument("neutral", r), "")).append("\n\n");
        }
        return riskSummary.toString();
    }

    private String buildPlanContext(FlowContext ctx) {
        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        StringBuilder debate = new StringBuilder();
        if (ts != null) {
            debate.append("=== 实时行情(基于此价格制定计划!) ===\n");
            debate.append("当前价格: ").append(ts.latestClose()).append("\n");
            debate.append("60日最高: ").append(ts.high60d()).append(" | 60日最低: ").append(ts.low60d()).append("\n");
            debate.append("20日均价: ").append(ts.ma20()).append(" | 最近成交量: ").append(ts.latestVolume()).append("\n");
            debate.append("RSI(14): ").append(ts.rsi14()).append("\n");
            debate.append("近期支撑: ").append(ts.support()).append(" | 近期阻力: ").append(ts.resistance()).append("\n\n");
        }
        // Real-time valuation from current quote (avoids LLM hallucinating stale PE)
        String quotePe = ctx.getAs(KEY.QUOTE_PE);
        String quotePeTtm = ctx.getAs(KEY.QUOTE_PE_TTM);
        String quotePb = ctx.getAs(KEY.QUOTE_PB);
        if (quotePe != null && !quotePe.isBlank()) {
            debate.append("=== 实时估值 (当前报价) ===\n");
            debate.append("PE(静): ").append(quotePe);
            if (quotePeTtm != null && !quotePeTtm.isBlank()) debate.append(" | PE(TTM): ").append(quotePeTtm);
            if (quotePb != null && !quotePb.isBlank()) debate.append(" | PB: ").append(quotePb);
            debate.append("\n\n");
        }
        debate.append("投资论点:\n").append(ctx.<String>getAs(KEY.THESIS)).append("\n\n");
        debate.append("=== 多轮辩论 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String ba = ctx.getAs(KEY.debate_argument("bull", r));
            String bea = ctx.getAs(KEY.debate_argument("bear", r));
            debate.append("\n第").append(r + 1).append("轮:\n");
            debate.append("多方: ").append(ba != null ? ba : "无").append("\n");
            debate.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
        appendContext(debate, DebateNeutral.buildContext(ctx));
        appendContext(debate, Observer.buildContext(ctx));
        appendContext(debate, CatalystHunter.buildContext(ctx));
        return debate.toString();
    }

    private String buildTraderInput(FlowContext ctx) {
        var sb = new StringBuilder();
        String planCtx = ctx.getAs(KEY.INVESTMENT_PLAN);
        sb.append(planCtx != null ? planCtx : ctx.getAs(KEY.THESIS));

        // Inject structured plan parameters for precise execution
        String entryRange = ctx.getAs(KEY.LLM_PLAN_ENTRY_RANGE);
        String stopLoss = ctx.getAs(KEY.LLM_PLAN_STOP_LOSS);
        String target = ctx.getAs(KEY.LLM_PLAN_TARGET);
        String horizon = ctx.getAs(KEY.LLM_PLAN_HORIZON);
        if (entryRange != null && !entryRange.isBlank() || stopLoss != null && !stopLoss.isBlank()) {
            sb.append("\n\n=== 计划参数（结构化，优先使用） ===");
            if (entryRange != null && !entryRange.isBlank())
                sb.append("\n入场区间: ").append(entryRange);
            if (stopLoss != null && !stopLoss.isBlank())
                sb.append("\n止损价: ").append(stopLoss);
            if (target != null && !target.isBlank())
                sb.append("\n目标价: ").append(target);
            if (horizon != null && !horizon.isBlank())
                sb.append("\n持仓周期: ").append(horizon);
        }
        return sb.toString();
    }

    private String buildFinalDecisionInput(FlowContext ctx) {
        StringBuilder full = new StringBuilder();
        var pmTs = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        if (pmTs != null) {
            full.append("=== 当前行情 ===\n最新收盘: ").append(pmTs.latestClose())
                .append(" | 5日涨跌: ").append(pmTs.chg5d()).append("%")
                .append(" | 60日最高: ").append(pmTs.high60d())
                .append(" | 60日最低: ").append(pmTs.low60d()).append("\n");
            String pmPe = ctx.getAs(KEY.QUOTE_PE);
            String pmPeTtm = ctx.getAs(KEY.QUOTE_PE_TTM);
            String pmPb = ctx.getAs(KEY.QUOTE_PB);
            if (pmPe != null && !pmPe.isBlank())
                full.append("PE(静): ").append(pmPe)
                    .append(pmPeTtm != null && !pmPeTtm.isBlank() ? " | PE(TTM): " + pmPeTtm : "")
                    .append(pmPb != null && !pmPb.isBlank() ? " | PB: " + pmPb : "")
                    .append("\n");
            full.append("\n");
        }
        String financials = ctx.<String>getAs(KEY.STRUCTURED_FINANCIALS);
        if (financials != null && !financials.isBlank())
            full.append(financials).append('\n');
        appendSection(full, "风险量化指标", ctx.<String>getOrDefault(KEY.VOLATILITY_METRICS, ""));
        appendSection(full, "投资论点", ctx.<String>getAs(KEY.THESIS));
        if (memory != null) {
            String styleId = ctx.<String>getOrDefault(KEY.INVEST_STYLE_ID, "value");
            appendContext(full, memory.getPastContextForPrompt(ctx.getAs(KEY.CODE), styleId));
            appendContext(full, memory.getPastContextFull(ctx.getAs(KEY.CODE), styleId));
            appendContext(full, memory.getCalibrationContext(ctx.getAs(KEY.CODE), styleId));
        }
        appendContext(full, Observer.buildContext(ctx));
        appendSection(full, "投资计划", ctx.<String>getOrDefault(KEY.INVESTMENT_PLAN, ""));
        // Structured plan parameters for precise decision-making
        String planHorizon = ctx.<String>getOrDefault(KEY.LLM_PLAN_HORIZON, "");
        if (!planHorizon.isBlank())
            full.append("[计划持仓周期: ").append(planHorizon)
                .append(" | 风格要求: ").append(investStyle.time().defaultHorizon()).append("]\n");
        String planRiskReward = ctx.<String>getOrDefault(KEY.LLM_PLAN_RISK_REWARD, "");
        if (!planRiskReward.isBlank())
            full.append("[风险收益比: ").append(planRiskReward).append("]\n");
        appendSection(full, "交易方案", ctx.<String>getOrDefault(KEY.TRADER_PLAN, ""));
        appendContext(full, DebateSummarizer.summarizeRisk(ctx, riskRounds, debateCompress));
        appendContext(full, DebateSummarizer.summarizeDebate(ctx, debateRounds, debateCompress));
        appendContext(full, AssumptionExtractor.buildContext(ctx));
        appendContext(full, DebateNeutral.buildContext(ctx));
        appendContext(full, CatalystHunter.buildContext(ctx));
        return full.toString();
    }

    private static void appendContext(StringBuilder sb, String text) {
        if (text != null && !text.isBlank()) sb.append(text).append("\n");
    }

    private static void appendSection(StringBuilder sb, String title, String body) {
        if (body == null || body.isBlank()) return;
        sb.append("=== ").append(title).append(" ===\n").append(body).append("\n\n");
    }

    // ═══════════════════════════════════════════════════════════════
    // Collect
    // ═══════════════════════════════════════════════════════════════

    private void collectData(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();

        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        LOG.info("Data collection starting for {}@{}", code, market);
        try {
            LocalDate btDate = ctx.getAs(KEY.BACKTEST_DATE);

            // 构建 StockIdentity（一次查表获取真实名称）
            var identity = dataService.resolveIdentity(code, market);
            String name = identity.name();

            // Create data session — anchors this diagnosis for on-demand analyst queries
            if (store != null) {
                ctx.put(KEY.DATA_SESSION, store.newSession(code, market, btDate));
                ctx.put(KEY.DATA_STORE, store);
            }

            // DataService — 统一 StockIdentity 入口
            var bars = btDate != null
                ? klineRepo.query(code, market, btDate.minusDays(250), btDate)
                : dataService.getKLine(identity);
            ctx.put(KEY.NAME, name);
            ctx.put(KEY.BARS, bars);

            // StockInfo — 分类元数据注入管线
            ctx.put(KEY.STOCK_IDENTITY, identity);
            ctx.put(KEY.STOCK_INFO, dataService.getStockInfo(identity));

            // Snapshot live PE/PB for PM prompt
            if (btDate == null) {
                try {
                    var quote = dataService.getQuote(identity);
                    if (quote != null) {
                        if (quote.pe() != null) ctx.put(KEY.QUOTE_PE, quote.pe().toString());
                        if (quote.peTtm() != null) ctx.put(KEY.QUOTE_PE_TTM, quote.peTtm().toString());
                        if (quote.pb() != null) ctx.put(KEY.QUOTE_PB, quote.pb().toString());
                    }
                } catch (Exception e) {
                    LOG.debug("Quote PE/PB fetch failed: {}", e.getMessage());
                }
            }

            // Compute indicators (diagnosis concern, stays here)
            computeIndicators(ctx, bars, code);
            NodeOutput.put(ctx, "collect", name + " | K线: " + bars.size() + " 条", "neutral");
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Data collection done for {}@{} (K-line: {} bars, {} ms)", code, market,
                bars.size(), elapsed);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Data collection failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.ERROR_COLLECT, e.getMessage());
            ctx.stop();
        }
    }

    private void computeIndicators(FlowContext ctx, List<? extends KLineBar> bars, String code) {
        if (bars.isEmpty()) return;
        var closes = new ArrayList<BigDecimal>();
        for (var kb : bars) closes.add(kb.close());
        ctx.put(KEY.VOLATILITY_METRICS, RiskMetrics.format(RiskMetrics.compute(closes)));
        var ts = TechnicalSummary.compute(bars);
        if (ts != null) ctx.put(KEY.TECHNICAL_SUMMARY, ts);
        var ws = TechnicalSummary.computeWeekly(bars);
        if (ws != null) ctx.put(KEY.WEEKLY_SUMMARY, ws);
        var ms = TechnicalSummary.computeMonthly(bars);
        if (ms != null) ctx.put(KEY.MONTHLY_SUMMARY, ms);
    }

    // ═══════════════════════════════════════════════════════════════
    // Quality Gate (P0)
    // ═══════════════════════════════════════════════════════════════

    /** Generate LLM reflection on a past decision given the actual outcome. */
    private String generateReflection(DiagnosisMemory.PastEntry e,
                                       double raw, double alpha, int days,
                                       String prevReflection, String investStyle) {
        try {
            String styleNote = investStyle != null
                ? "Invest style at time of decision: " + investStyle + "\n"
                : "";
            String selfCritique = "";
            if (prevReflection != null && !prevReflection.isBlank()) {
                selfCritique = String.format("""

                    === 上次反思回顾 (同投资风格) ===
                    你对上一次诊断的反思如下:
                    %s

                    请评估: 上次反思中提到的教训在这次是否得到印证?
                    哪些判断对了, 哪些错了? 这次的新教训和上次的有何关联?
                    请在 lessons 中标注 "延续上次" 或 "新发现"。
                    """, prevReflection.length() > 300 ? prevReflection.substring(0, 300) + "..." : prevReflection);
            }
            String prompt = String.format("""
                You are a trading analyst reviewing your own past decision now that the outcome is known.
                Produce a structured self-reflection as JSON:
                {
                  "llm_reflection_verdict": "correct" or "wrong",
                  "llm_reflection_thesis_breakdown": "<bullet points: each analyst thesis vs what actually happened>",
                  "llm_reflection_lessons": "<1-2 concrete, specific lessons for next time>",
                  "llm_reflection_confidence_delta": <integer -50 to +50, based on |originalConfidence - accuracy|>,
                  "llm_reflection_continuity": "<how this connects to previous reflection, or '' if first time>"
                }
                %sStock: %s | Decision: %s | Original confidence: %d%%
                Outcome after %d days: raw %+.1f%% | alpha %+.1f%%

                Original reasoning (thesis + analyst reports):
                %s

                Analyst reports at decision time:
                %s
                %s
                """, styleNote, e.ticker(), e.decision(), e.confidence(), days, raw * 100, alpha * 100,
                e.reasoning() != null && e.reasoning().length() > 500
                    ? e.reasoning().substring(0, 500) + "..." : e.reasoning(),
                e.reportsJson() != null ? e.reportsJson() : "(no analyst reports)",
                selfCritique);
            JsonObject r = fastLlm.chatStructured("Output valid JSON with structured reflection.", prompt);
            if (r == null) return "反思生成失败";
            String verdict = NodeOutput.nv(r, KEY.LLM_REFLECTION_VERDICT, "unknown");
            String breakdown = NodeOutput.nv(r, KEY.LLM_REFLECTION_THESIS_BREAKDOWN, "");
            String lessons = NodeOutput.nv(r, KEY.LLM_REFLECTION_LESSONS, "");
            String delta = r.get(KEY.LLM_REFLECTION_CONFIDENCE_DELTA) != null ? r.get(KEY.LLM_REFLECTION_CONFIDENCE_DELTA).toString() : "0";
            String continuity = NodeOutput.nv(r, KEY.LLM_REFLECTION_CONTINUITY, "");
            return String.format("""
                方向判断: %s
                收益: raw %+.1f%% | alpha %+.1f%% | 持仓 %d天

                === 逐条验证 ===
                %s

                === 教训 ===
                %s

                置信度调整: %s 点
                %s
                """, verdict, raw * 100, alpha * 100, days, breakdown, lessons, delta,
                continuity.isBlank() ? "" : "\n=== 与上次反思的关联 ===\n" + continuity);
        } catch (Exception ex) {
            return "反思生成失败: " + ex.getMessage();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Manager
    // ═══════════════════════════════════════════════════════════════
    // Multi-round Debate
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // Phase 2: Investment Plan
    // ═══════════════════════════════════════════════════════════════

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener) {
        return runGraph(code, market, graph, mode, listener, null);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride) {
        long t0 = System.currentTimeMillis();

        // Set diagnostic context for structured logging across all DAG nodes
        DiagnosticContext.set(code, market.name());
        try {
            ensureEngineReady();
            FlowContext ctx = FlowContext.of();
            ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market); ctx.put(KEY.MODE, mode);
            if (listener != null) ctx.put(KEY.LISTENER, listener);
            InvestStyleProfile activeStyle = investStyleOverride != null && !investStyleOverride.isBlank()
                ? InvestStyleProfile.of(investStyleOverride) : investStyle;
            ctx.put(KEY.INVEST_STYLE_CTX, activeStyle.toContext());
            ctx.put(KEY.INVEST_STYLE_ID, activeStyle.id());

            if (eventBus != null)
                eventBus.publish(new AgentEvent.DiagnosisStarted(code, market.name()));

            if (eventBus != null)
                eventBus.publish(new MetricEvent.DiagnosisStarted(code, market.name(), mode));

            if (memory != null) memory.getPending(code).ifPresent(pending -> {
                try {
                    resolvePending(code, market, pending, pending.investStyle());
                } catch (Exception e) {
                    LOG.warn("Reflection resolve failed for {}: {}", code, e.getMessage());
                }
            });

            try {
                engine.eval(graph, ctx);
            } catch (Exception e) {
                long durationMs = System.currentTimeMillis() - t0;
                LOG.error("Diagnosis failed for {} after {} ms", code, durationMs, e);
                if (eventBus != null) {
                    eventBus.publish(new AgentEvent.DiagnosisFailed(code, e.getMessage()));
                    eventBus.publish(new MetricEvent.DiagnosisFailure(code, market.name(), e.getMessage()));
                }
                throw e;
            }
            var result = buildResult(code, ctx, mode);
            if (listener != null) listener.onEvent(DiagnosisEvent.result(result));
            if (memory != null && result != null) memory.markPending(code, activeStyle.id(), market, result);

            long durationMs = System.currentTimeMillis() - t0;
            if (eventBus != null && result != null) {
                eventBus.publish(new AgentEvent.DiagnosisDone(code, market.name(),
                        result.decision().name(),
                        result.confidence() != null ? result.confidence().intValue() : 0,
                        result.position() != null ? result.position().intValue() : 0));
                eventBus.publish(new MetricEvent.DiagnosisSuccess(code, market.name(), durationMs));
            }
            LOG.info("Diagnosis complete for {}: decision={} confidence={} position={}% elapsed={}ms",
                    code, result.decision(), result.confidence(), result.position(), durationMs);
            return result;
        } finally {
            // Always clear diagnostic context to avoid leaking to thread pool
            DiagnosticContext.clear();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 2: Trader
    // ═══════════════════════════════════════════════════════════════

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener) {
        return diagnose(ticker, market, listener, null);
    }

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener,
                                     String investStyleOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) style={}", ticker, code, investStyleOverride != null ? investStyleOverride : investStyle.id());
        return runGraph(code, market, buildGraph(), "full", listener, investStyleOverride);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 3: Three-way Risk Debate (cycling)
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // Phase 4: Final PM with Position
    // ═══════════════════════════════════════════════════════════════

    private void finalDecide(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();

        Market market = ctx.getAs(KEY.MARKET);
        String code = ctx.getAs(KEY.CODE);
        LOG.info("PM final decision starting for {}@{}", code, market);
        try {
            String styleCtx = ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, investStyle.toContext());
            String pmInput = styleCtx + "\n\n" + buildFinalDecisionInput(ctx);
            LOG.info("PM input context: {} chars, ~{} tokens",
                pmInput.length(), TokenCounter.estimate(pmInput));
            JsonObject d = thinkingLlm.chatStructured(DiagnosisPrompts.pm(market), pmInput);
            String dec = NodeOutput.nv(d, KEY.LLM_PM_DECISION, "HOLD").toUpperCase();
            String reason = NodeOutput.nv(d, KEY.LLM_PM_REASONING, "");
            int confidence = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_CONFIDENCE, "50"));
            int pos = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_POSITION, "0"));

            // ── Code-level safety cap: philosophy position limit is a HARD constraint
            int maxPct = investStyle.risk().maxPositionPct();
            if (pos > maxPct) {
                LOG.warn("PM position {}%% exceeds philosophy limit {}%% for {} — clamping",
                    pos, maxPct, investStyle.id());
                pos = maxPct;
            }

            ctx.put(KEY.PM_DECISION, dec);
            ctx.put(KEY.PM_CONFIDENCE, String.valueOf(confidence));
            ctx.put(KEY.PM_REASONING, reason);
            NodeOutput.put(ctx, "pm", reason,
                "BUY".equals(dec) ? "bullish" : "SELL".equals(dec) ? "bearish" : "neutral");
            ctx.put(KEY.PM_POSITION, String.valueOf(pos));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("PM decision for {}: {} (conf={}%, pos={}%, {} ms)",
                code, dec, confidence, pos, elapsed);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("PM failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.PM_DECISION, "HOLD");
            ctx.put(KEY.PM_CONFIDENCE, "50");
            ctx.put(KEY.PM_REASONING, "异常: " + e.getMessage());
            ctx.put(KEY.PM_POSITION, "0");
            ctx.put(KEY.ERROR_PM, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Result assembly
    // ═══════════════════════════════════════════════════════════════

    // ── Helpers ───────────────────────────────────────────────────

    // ── Plan / Trader / PM prompts ─────────────────────────

    private void qualityGate(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();

        try {
            String code = ctx.getAs(KEY.CODE);
            Market market = ctx.getAs(KEY.MARKET);
            LOG.info("Quality gate running for {}@{}", code, market);

            var snapshot = qualityGateService.assess(ctx, AnalystRegistry.ALL, code);
            ctx.put(KEY.QUALITY_SUMMARY, snapshot.summary());
        NodeOutput.put(ctx, "quality_gate",
                (7 - snapshot.failCount()) + "/7 通过, " + snapshot.totalChars() + " chars",
                snapshot.failCount() == 0 ? "bullish" : snapshot.failCount() <= 2 ? "neutral" : "bearish");
            ctx.put(KEY.QUALITY_FAILURE_COUNT, snapshot.failCount());
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Quality gate done for {}: {}/7 passing, {} chars ({} ms)", code, 7 - snapshot.failCount(), snapshot.totalChars(), elapsed);

        } catch (Exception e) {
            LOG.error("Quality gate failed: {}", e.getMessage(), e);
            NodeOutput.put(ctx, "quality_gate", "质量门控异常: " + e.getMessage(), "neutral");
            ctx.put(KEY.ERROR_QUALITY_GATE, e.getMessage());
        }
    }

    private void makePlan(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        LOG.info("Investment plan starting for {}", code);

        Market market = ctx.getAs(KEY.MARKET);
        String debate = buildPlanContext(ctx);
        try {
            String styleCtx = ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, investStyle.toContext());
            JsonObject plan = deepLlm.chatStructured(
                DiagnosisPrompts.plan(market), styleCtx + "\n\n" + debate);
            if (plan == null) throw new Exception("LLM returned null");
            String ip = NodeOutput.nv(plan, KEY.LLM_PLAN, "投资计划生成失败");
            ctx.put(KEY.INVESTMENT_PLAN, ip);
            // Structured plan fields — consumed by Trader, DebateRisk, PM
            ctx.put(KEY.LLM_PLAN_ENTRY_RANGE, NodeOutput.nv(plan, KEY.LLM_PLAN_ENTRY_RANGE, ""));
            ctx.put(KEY.LLM_PLAN_STOP_LOSS, NodeOutput.nv(plan, KEY.LLM_PLAN_STOP_LOSS, ""));
            ctx.put(KEY.LLM_PLAN_TARGET, NodeOutput.nv(plan, KEY.LLM_PLAN_TARGET, ""));
            ctx.put(KEY.LLM_PLAN_HORIZON, NodeOutput.nv(plan, KEY.LLM_PLAN_HORIZON, "中期"));
            ctx.put(KEY.LLM_PLAN_RISK_REWARD, NodeOutput.nv(plan, KEY.LLM_PLAN_RISK_REWARD, "中性"));
            if (plan.get(KEY.LLM_PLAN_CATALYSTS) != null)
                ctx.put(KEY.LLM_PLAN_CATALYSTS, plan.get(KEY.LLM_PLAN_CATALYSTS).toString());
            NodeOutput.put(ctx, "plan", ip,
                NodeOutput.nv(plan, KEY.LLM_PLAN_OVERALL_BIAS, "neutral"));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Investment plan done for {} ({} ms)", code, elapsed);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Investment plan failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.INVESTMENT_PLAN, "投资计划生成失败: " + e.getMessage());
            ctx.put(KEY.ERROR_PLAN, e.getMessage());
            ctx.stop();
        }
    }

    private void trade(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        LOG.info("Trader starting for {}", code);

        Market market = ctx.getAs(KEY.MARKET);
        String styleCtx = ctx.<String>getOrDefault(KEY.INVEST_STYLE_CTX, investStyle.toContext());
        String planCtx = styleCtx + "\n\n" + buildTraderInput(ctx);
        try {
            JsonObject tr = fastLlm.chatStructured(DiagnosisPrompts.trader(market), planCtx);
            if (tr == null) throw new Exception("LLM returned null");
            String tp = NodeOutput.nv(tr, KEY.LLM_TRADER_STRATEGY, "交易方案生成失败");
            ctx.put(KEY.TRADER_PLAN, tp);
            NodeOutput.put(ctx, "trader", tp, "neutral");
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Trader done for {} ({} ms)", code, elapsed);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Trader failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.TRADER_PLAN, "交易方案生成失败: " + e.getMessage());
            ctx.put(KEY.ERROR_TRADER, e.getMessage());
            ctx.stop();
        }
    }
}
