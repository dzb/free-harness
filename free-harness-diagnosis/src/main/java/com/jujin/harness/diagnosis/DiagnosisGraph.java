package com.jujin.harness.diagnosis;
import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.role.RoleCatalog;
import com.jujin.harness.diagnosis.DiagnosisResult.AnalystReport;
import com.jujin.harness.diagnosis.DiagnosisResult.Decision;


import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.diagnosis.node.AssumptionExtractor;
import com.jujin.harness.diagnosis.node.CatalystHunter;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.debate.DebateBullBear;
import com.jujin.harness.diagnosis.debate.DebateNeutral;
import com.jujin.harness.diagnosis.debate.DebateRisk;
import com.jujin.harness.diagnosis.debate.DebateSummarizer;
import com.jujin.harness.diagnosis.debate.BiasHunter;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.DiagnosisPrompts;
import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import com.jujin.harness.diagnosis.prompt.TokenEstimator;
import com.jujin.harness.market.notification.NotificationEvent;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.DiagnosticContext;
import com.jujin.harness.market.indicator.RiskMetrics;
import com.jujin.harness.market.indicator.TechnicalSummary;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.MetricEvent;
import com.jujin.harness.market.service.MarketDataFacade;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockInfo;
import com.jujin.harness.market.store.CachedDataReader;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.TickerResolver;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.*;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.event.EventBus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Multi-market stock diagnosis as a freeway-flow DAG.
 *
 * <pre>
 * Collect → fork(PARALLEL) 7 analysts → join(PARALLEL) → QualityGate → Manager
 *   → Bull0 → Bear0 → Bull1 → Bear1  (2 rounds)
 *   → [DebateNeutral]  (full only, evaluates debate quality)
 *   → BiasHunter(观察员) → [Catalyst] → Plan → Trader
 *   → risk_round_0 → risk_round_1  (each = one call producing all three stances)
 *   → PM(position + decision)
 * </pre>
 */
public final class DiagnosisGraph {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisGraph.class);
    private final LlmClient deepLlm;
    private final LlmClient thinkingLlm;
    private final InvestStyleProfile investStyle;
    private final DiagnosisMemory memory;
    private final KLineStore klineRepo;
    private final DataFeed dataFeed;
    private final EventBus eventBus;
    @Inject private LlmClient fastLlm;
    /**
     * Round counts are defined by the static DAG in {@code graphs/stock-diagnosis.json};
     * {@link PipelineContract} mirrors them. They are not config-driven because the
     * graph's round nodes are baked in at build time.
     */
    /**
     * Configurable debate rounds (0..{@link PipelineContract#DEBATE_ROUNDS_MAX});
     * 0 = 多空辩论与中立裁判整段关闭（默认）。图按 {@code debate_rounds} 路由，
     * observer/风险轮/catalyst 不受影响。
     */
    @Symbol("${DIAGNOSIS_DEBATE_ROUNDS:0}") private int debateRoundsConfig;
    /** 单次诊断整体预算（分钟，审计 F-27）。SSE 断连中止覆盖交互式场景；
     *  本预算兜底所有模式：超时 → ctx.stop() + 中断引擎等待体 → run 以失败收场
     *  （不落缓存、不写记忆），在途 LLM 调用由各自 120s HTTP 超时自然收敛。 */
    @Symbol("${DIAGNOSIS_TIMEOUT_MINUTES:25}") private int diagnosisTimeoutMin;
    @Symbol("${DIAGNOSIS_TOKEN_BUDGET:0}") private long diagnosisTokenBudget;
    /** quality_gate 硬失败达到多少份报告即中止（1–7；默认 4，见 QualityGateService.ABORT_THRESHOLD）。 */
    @Symbol("${DIAGNOSIS_QUALITY_ABORT_FAILURES:4}") private int qualityAbortFailures = QualityGateService.ABORT_THRESHOLD;
    private static final int RISK_ROUNDS = PipelineContract.RISK_ROUNDS;
    /**
     * Per-report caps when feeding raw analyst reports to the PM, split by the
     * role's weight under the active style. High-weight roles keep enough text to
     * carry the judgement and its numbers; roles the style treats as noise are
     * clipped harder, which both cuts tokens and enforces the weighting the PM
     * prompt asks for. Industry values measured 800-1300 chars per report.
     */
    private static final int PM_REPORT_HIGH_WEIGHT_CHARS = 1200;
    private static final int PM_REPORT_LOW_WEIGHT_CHARS = 450;
    @Symbol("${DIAGNOSIS_DEBATE_COMPRESS:false}") private boolean debateCompress;
    private volatile String dagJson; // cached DAG JSON for freshness fingerprint (getDagJson 无锁读, 需可见性)
    // ── IoC field-injected sub-components ──────────────────────
    @Inject private com.jujin.harness.diagnosis.DiagnosisClosureService diagnosisCloser;
    @Inject private com.jujin.harness.market.store.IndexKLineStore indexRepo;
    @Inject private com.jujin.harness.infra.memory.MemoryStore memoryStore;
    @Inject private BiasHunter observer;
    @Inject private QualityGateService qualityGateService;
    @Inject private CachedDataReader store;
    @Inject private MarketDataFacade dataService;
    @Inject private FlowEngine engine;
    private volatile boolean engineReady;
    private volatile Graph cachedGraph;

    @Inject
    public DiagnosisGraph(@Inject("deep") LlmClient deepLlm,
                        @Inject("thinking") LlmClient thinkingLlm,
                        @Inject DataFeed dataFeed,
                        @Inject DiagnosisMemory memory,
                        @Inject KLineStore klineRepo,
                        @Inject EventBus eventBus,
                        @Symbol("${AGENT_INVEST_STYLE:value}") String styleId) {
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
        Double benchmarkReturn = fetchBenchmarkReturn(market, decisionDate);
        Double alphaReturn = benchmarkReturn == null ? null : rawReturn - benchmarkReturn;
        int holdingDays = (int) ChronoUnit.DAYS.between(decisionDate, com.jujin.harness.market.TimeUtils.nowCn());

        String style = investStyle != null ? investStyle : pending.investStyle();
        try {
            String reflection = generateReflection(pending, rawReturn, alphaReturn, holdingDays,
                memory != null ? memory.getLastReflection(code, style) : null, style);
            memory.resolve(code, style, new DiagnosisMemory.Outcome(rawReturn, alphaReturn, holdingDays, reflection));
            LOG.info("Reflection resolved for {}: raw={}", code, String.format("%+.1f%%", rawReturn * 100));
        } catch (Exception e) {
            LOG.warn("Reflection generation failed for {}: {}", code, e.getMessage());
        }
    }

    private BigDecimal fetchCurrentPrice(String code, Market market) {
        try {
            var bars = klineRepo.query(code, market,
                    com.jujin.harness.market.TimeUtils.nowCn().minusDays(5), com.jujin.harness.market.TimeUtils.nowCn());
            return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
        } catch (Exception e) { return null; }
    }

    /** Fetch close price closest to (and on or before) the given date. */
    private BigDecimal fetchPriceAtDate(String code, Market market, LocalDate date) {
        try {
            var bars = klineRepo.query(code, market, date.minusDays(5), date);
            return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
        } catch (Exception e) { return null; }
    }

    /** Market benchmark return over the same period; null = benchmark unavailable (not zero). */
    private Double fetchBenchmarkReturn(Market market, LocalDate fromDate) {
        if (indexRepo == null) return null;   // 指数库未注入（单测/旧装配）→ 未知
        String benchCode = com.jujin.harness.market.IndexCode.HS300;
        try {
            LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
            var bars = indexRepo.query(benchCode, fromDate.minusDays(5), today);
            if (bars.isEmpty()) return null;
            BigDecimal thenPrice = null, nowPrice = null;
            for (var b : bars) {
                if (!b.date().isAfter(fromDate)) thenPrice = b.close();
                nowPrice = b.close();
            }
            if (thenPrice == null || nowPrice == null || thenPrice.signum() == 0) return null;
            return nowPrice.subtract(thenPrice).divide(thenPrice, 4, RoundingMode.HALF_UP).doubleValue();
        } catch (Exception e) {
            LOG.debug("Benchmark unavailable for {}: {}", market, e.getMessage());
            return null;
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
                    ? Market.parse(entry.market()) : Market.CN;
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
        return diagnoseLight(ticker, market, listener, investStyleOverride, null);
    }

    /** 同 {@link #diagnose(String, Market, DiagnosisEvent.Listener, String, String)} — light 模式 + 账户上下文。 */
    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener,
                                         String investStyleOverride, String accountId) {
        return diagnoseLight(ticker, market, listener, investStyleOverride, accountId, null);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener,
                                         String investStyleOverride, String accountId,
                                         String attachmentText) {
        return diagnoseLight(ticker, market, listener, investStyleOverride, accountId,
            attachmentText, null);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener,
                                         String investStyleOverride, String accountId,
                                         String attachmentText, AnalysisEvidencePack evidence) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, buildGraph(), "light", listener, investStyleOverride,
            accountId, attachmentText, evidence);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener) {
        return diagnoseLight(ticker, market, listener, null);
    }

    /** Common graph execution + result building. */
    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode) {
        return runGraph(code, market, graph, mode, null);
    }

    /**
     * Fail-fast on the static graph: structural problems surface before the
     * first evaluation. Handler wiring itself lives in the module (named
     * {@code TaskHandler} bindings resolved as {@code @name}); an unknown
     * name fails at first resolution with the missing id and how to bind it.
     */
    private void ensureEngineReady() {
        if (engineReady) return;
        synchronized (this) {
            if (engineReady) return;
            PipelineContract.validate(buildGraph());
            engineReady = true;
        }
    }

    public Graph buildGraph() {
        Graph g = cachedGraph;
        if (g != null) return g;
        try {
            try (var in = getClass().getClassLoader()
                    .getResourceAsStream("graphs/stock-diagnosis.json")) {
                if (in == null) throw new java.io.FileNotFoundException("graphs/stock-diagnosis.json");
                dagJson = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            cachedGraph = com.jujin.freeway.flow.GraphSpec.fromText(dagJson).create();
            return cachedGraph;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to load diagnosis graph", e);
        }
    }

    /** Cached DAG JSON for freshness fingerprint. */
    public String getDagJson() { return dagJson; }
    /** Debate rounds for freshness fingerprint. */
    public int debateRounds() { return effectiveDebateRounds(); }

    /** Configured debate rounds, clamped to what the graph can route (0 = off 是合法值). */
    private int effectiveDebateRounds() {
        return PipelineContract.clampDebateRounds(debateRoundsConfig);
    }
    /** Risk rounds for freshness fingerprint. */
    public int riskRounds() { return RISK_ROUNDS; }

    // mode: "light" | "full"
    private DiagnosisResult buildResult(String code, FlowContext ctx, String mode) {
        boolean isLight = "light".equals(mode);
        boolean isFull = "full".equals(mode);

        Decision decRaw = DiagnosisResult.Decision.fromLlm(ctx.<String>getOrDefault(DiagnosisKeys.PM_DECISION, "HOLD"));
        Decision dec = decRaw != null ? decRaw : Decision.HOLD;
        List<AnalystReport> reports = new ArrayList<>();
        for (var a : AnalystRegistry.ALL) {
            reports.add(new AnalystReport(a.role(),
                NodeOutput.output(ctx, a.role()),
                NodeOutput.sentiment(ctx, a.role()),
                NodeOutput.confidence(ctx, a.role())));
        }

        String debateText = buildDebateText(ctx, !isLight);
        String riskSummary = buildRiskSummary(ctx, isFull);
        String plan = ctx.<String>getOrDefault(DiagnosisKeys.INVESTMENT_PLAN, "");
        String trader = ctx.<String>getOrDefault(DiagnosisKeys.TRADER_PLAN, "");
        String posStr = ctx.<String>getOrDefault(DiagnosisKeys.PM_POSITION, "0");
        BigDecimal pos = posStr != null && !posStr.isBlank()
            ? new BigDecimal(posStr) : BigDecimal.ZERO;

        var failedNodes = collectDegradedNodes(ctx, isFull);
        // 审计 2026-11-18 P2-1：as-of 跑（BACKTEST_DATE 有值）用该历史日期作为诊断日期，
        // 否则用 CN 时区今天——否则历史日期跑出的结果全标成当天。
        LocalDate runDate = ctx.getAs(DiagnosisKeys.BACKTEST_DATE);
        if (runDate == null) runDate = com.jujin.harness.market.TimeUtils.nowCn();
        return new DiagnosisResult(code, ctx.getAs(DiagnosisKeys.NAME), runDate.toString(),
            dec, new BigDecimal(ctx.<String>getOrDefault(DiagnosisKeys.PM_CONFIDENCE, "50")),
            ctx.<String>getOrDefault(DiagnosisKeys.PM_REASONING, ""),
            reports, debateText, plan, trader, riskSummary, pos,
            ctx.<StockInfo>getAs(DiagnosisKeys.STOCK_INFO),
            ctx.<String>getOrDefault(DiagnosisKeys.PM_KEY_FACTOR, ""),
            ctx.<String>getOrDefault(DiagnosisKeys.PM_DISSENT_RULING, ""),
            ctx.<String>getOrDefault(DiagnosisKeys.PM_INVALIDATION, ""),
            ctx.<String>getOrDefault(DiagnosisKeys.PM_CONFIDENCE_BASIS, ""),
            ctx.<String>getOrDefault(DiagnosisKeys.ASSUMPTIONS, ""),   // assumptions 节点产物
            "dag", failedNodes, false,
            ctx.<AnalysisEvidencePack>getAs(DiagnosisKeys.ANALYSIS_EVIDENCE));
    }

    /**
     * 软降级节点收集（审计 3.2）：error_* 键（裁剪/跳过标记除外）+ 失败占位文案。
     * 让"坏一半"的报告可被下游与用户分辨，而非与完美 run 同形。
     */
    private static List<String> collectDegradedNodes(FlowContext ctx, boolean isFull) {
        var out = new ArrayList<String>();
        for (var a : com.jujin.harness.diagnosis.role.AnalystRegistry.ALL) {
            checkDegraded(ctx, a.role(), out);
        }
        for (String n : new String[]{"manager", "assumptions", "neutral_debate",
                "observer", "catalyst", "quality_gate", "pm_tier"}) {
            checkDegraded(ctx, n, out);
        }
        if (isFull) {
            int rounds = clampDebateRoundsFromCtx(ctx);
            for (int r = 0; r < rounds; r++) {
                checkDegraded(ctx, PipelineContract.debateNodeId("bull", r), out);
                checkDegraded(ctx, PipelineContract.debateNodeId("bear", r), out);
            }
            for (int r = 0; r < PipelineContract.RISK_ROUNDS; r++) {
                checkDegraded(ctx, PipelineContract.riskRoundNodeId(r), out);
            }
        }
        return List.copyOf(out);
    }

    private static int clampDebateRoundsFromCtx(FlowContext ctx) {
        Integer v = ctx.getAs(com.jujin.harness.diagnosis.dag.PipelineContract.DEBATE_ROUNDS_KEY);
        return v == null ? 2 : Math.max(1, Math.min(PipelineContract.DEBATE_ROUNDS_MAX, v));
    }

    private static void checkDegraded(FlowContext ctx, String node, List<String> out) {
        Object err = ctx.getAs(DiagnosisKeys.error(node));
        if (err != null) {
            String e = err.toString();
            if (!e.contains("跳过")) out.add(node);   // 浅度裁剪不算降级
            return;
        }
        String s = NodeOutput.output(ctx, node);
        if (com.jujin.harness.diagnosis.dag.DegradedSignals.isDegradedText(s)) {
            out.add(node);
        }
    }
    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    private String buildSynthesisContext(FlowContext ctx) {
        StringBuilder synth = new StringBuilder();
        appendContext(synth, DebateNeutral.buildContext(ctx));
        appendContext(synth, BiasHunter.buildContext(ctx));
        return synth.toString();
    }

    private String buildDebateText(FlowContext ctx, boolean includeRounds) {
        String synth = buildSynthesisContext(ctx);
        if (!includeRounds) return synth + "(浅度诊断)";
        StringBuilder debate = new StringBuilder(synth);
        for (int r = 0; r < PipelineContract.debateRoundsOf(ctx); r++) {
            String ba = ctx.<String>getAs(DiagnosisKeys.debate_argument("bull", r));
            String bea = ctx.<String>getAs(DiagnosisKeys.debate_argument("bear", r));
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
        for (int r = 0; r < RISK_ROUNDS; r++) {
            riskSummary.append("第").append(r + 1).append("轮:\n");
            riskSummary.append("激进: ").append(ctx.<String>getOrDefault(DiagnosisKeys.risk_argument("aggressive", r), "")).append("\n");
            riskSummary.append("保守: ").append(ctx.<String>getOrDefault(DiagnosisKeys.risk_argument("conservative", r), "")).append("\n");
            riskSummary.append("中性: ").append(ctx.<String>getOrDefault(DiagnosisKeys.risk_argument("neutral", r), "")).append("\n\n");
        }
        return riskSummary.toString();
    }

    private String buildPlanContext(FlowContext ctx) {
        var ts = ctx.<TechnicalSummary>getAs(DiagnosisKeys.TECHNICAL_SUMMARY);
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
        String quotePe = ctx.getAs(DiagnosisKeys.QUOTE_PE);
        String quotePeTtm = ctx.getAs(DiagnosisKeys.QUOTE_PE_TTM);
        String quotePb = ctx.getAs(DiagnosisKeys.QUOTE_PB);
        if (quotePe != null && !quotePe.isBlank()) {
            debate.append("=== 实时估值 (当前报价) ===\n");
            debate.append("PE(静): ").append(quotePe);
            if (quotePeTtm != null && !quotePeTtm.isBlank()) debate.append(" | PE(TTM): ").append(quotePeTtm);
            if (quotePb != null && !quotePb.isBlank()) debate.append(" | PB: ").append(quotePb);
            debate.append("\n\n");
        }
        // 摘要版：裁判与观察者审视的是结论与分歧，完整论证留给 plan/trader/PM
        debate.append("投资论点(摘要):\n")
            .append(com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest(ctx)).append("\n\n");
        debate.append("=== 多轮辩论 ===\n");
        for (int r = 0; r < PipelineContract.debateRoundsOf(ctx); r++) {
            String ba = ctx.getAs(DiagnosisKeys.debate_argument("bull", r));
            String bea = ctx.getAs(DiagnosisKeys.debate_argument("bear", r));
            debate.append("\n第").append(r + 1).append("轮:\n");
            debate.append("多方: ").append(ba != null ? ba : "无").append("\n");
            debate.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
        appendContext(debate, DebateNeutral.buildContext(ctx));
        appendContext(debate, BiasHunter.buildContext(ctx));
        appendContext(debate, CatalystHunter.buildContext(ctx));
        return debate.toString();
    }

    private String buildTraderInput(FlowContext ctx) {
        var sb = new StringBuilder();
        String planCtx = ctx.getAs(DiagnosisKeys.INVESTMENT_PLAN);
        sb.append(planCtx != null ? planCtx
            : com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest(ctx));

        // Inject structured plan parameters for precise execution
        String entryRange = ctx.getAs(DiagnosisKeys.LLM_PLAN_ENTRY_RANGE);
        String stopLoss = ctx.getAs(DiagnosisKeys.LLM_PLAN_STOP_LOSS);
        String target = ctx.getAs(DiagnosisKeys.LLM_PLAN_TARGET);
        String horizon = ctx.getAs(DiagnosisKeys.LLM_PLAN_HORIZON);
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
        String planCatalysts = ctx.getAs(DiagnosisKeys.LLM_PLAN_CATALYSTS);
        if (planCatalysts != null && !planCatalysts.isBlank())
            sb.append("\n计划催化事件: ").append(planCatalysts);
        return sb.toString();
    }

    /**
     * Reject decision/position combinations that contradict each other: a bearish
     * call carrying a meaningful new position (or a bullish call sized at zero) is
     * an internal inconsistency, not a nuance. Clamps and logs rather than failing,
     * so a single confused field cannot void an otherwise complete diagnosis.
     */
    private static int enforceDecisionPositionCoherence(String code, String decision,
                                                        int position, int confidence,
                                                        String styleId) {
        int cap;
        switch (decision) {
            case "SELL" -> cap = 0;
            case "UNDERWEIGHT" -> cap = 10;
            case "HOLD" -> cap = 20;
            case "OVERWEIGHT", "BUY" -> cap = 100;
            default -> cap = 100;
        }
        if (position > cap) {
            LOG.warn("PM decision/position incoherent for {}: {} with {}%% position"
                    + " (cap {}%%) — clamping position",
                code, decision, position, cap);
            position = cap;
        }
        if ("HOLD".equals(decision) && !StyleDirectives.holdIsAvailable(styleId)) {
            // Only reachable if the model returned an invalid decision despite the
            // prompt's hold policy. Downgrading to HOLD would contradict the style's
            // mandate, so surface it instead of silently accepting.
            LOG.warn("PM for {} returned HOLD under style {} which does not permit it"
                + " — decision kept but flagged for review", code, styleId);
        }
        // confidence 已由 LlmNumberParser 在解析处钳制到 [1,100] — 旧日志谎称 clamp
        return position;
    }

    private String buildFinalDecisionInput(FlowContext ctx) {
        StringBuilder full = new StringBuilder();
        var pmTs = ctx.<TechnicalSummary>getAs(DiagnosisKeys.TECHNICAL_SUMMARY);
        if (pmTs != null) {
            full.append("=== 当前行情 ===\n最新收盘: ").append(pmTs.latestClose())
                .append(" | 5日涨跌: ").append(pmTs.chg5d()).append("%")
                .append(" | 60日最高: ").append(pmTs.high60d())
                .append(" | 60日最低: ").append(pmTs.low60d()).append("\n");
            String pmPe = ctx.getAs(DiagnosisKeys.QUOTE_PE);
            String pmPeTtm = ctx.getAs(DiagnosisKeys.QUOTE_PE_TTM);
            String pmPb = ctx.getAs(DiagnosisKeys.QUOTE_PB);
            if (pmPe != null && !pmPe.isBlank())
                full.append("PE(静): ").append(pmPe)
                    .append(pmPeTtm != null && !pmPeTtm.isBlank() ? " | PE(TTM): " + pmPeTtm : "")
                    .append(pmPb != null && !pmPb.isBlank() ? " | PB: " + pmPb : "")
                    .append("\n");
            full.append("\n");
        }
        String financials = ctx.<String>getAs(DiagnosisKeys.STRUCTURED_FINANCIALS);
        if (financials != null && !financials.isBlank())
            full.append(financials).append('\n');
        var evidence = ctx.<AnalysisEvidencePack>getAs(DiagnosisKeys.ANALYSIS_EVIDENCE);
        if (evidence != null)
            appendSection(full, "系统因子证据(宿主计算, 固定快照)", evidence.promptText());
        appendSection(full, "风险量化指标", ctx.<String>getOrDefault(DiagnosisKeys.VOLATILITY_METRICS, ""));
        // 传输层：PM 看论点摘要（结论+关键证据），完整论证已由 plan 节点吸收；
        // thesis 全文另存 ctx 供审计。此前全文 20k+ 字符每次重传。
        appendSection(full, "投资论点（摘要）",
            com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest(ctx, 1_500));
        if (memory != null) {
            String styleId = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, "value");
            // 2026-11-16：getPastContextForPrompt（单条最近复盘）已包含在
            // getPastContextFull（四象限全量，含 sameTickerSameStyle）之内，
            // 同时注入是重复传输 —— 只保留 Full + 标定上下文。
            appendContext(full, memory.getPastContextFull(ctx.getAs(DiagnosisKeys.CODE), styleId));
            appendContext(full, memory.getCalibrationContext(ctx.getAs(DiagnosisKeys.CODE), styleId));
        }
        appendContext(full, BiasHunter.buildContext(ctx));
        appendSection(full, "管线完整性", NodeOutput.output(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.NODE_COMPLETENESS));
        appendSection(full, "系统证据先验(Java计算, 决策起点)",
            com.jujin.harness.diagnosis.dag.EvidencePrior.build(ctx));
        appendSection(full, "投资计划", ctx.<String>getOrDefault(DiagnosisKeys.INVESTMENT_PLAN, ""));
        // Structured plan parameters for precise decision-making
        String planHorizon = ctx.<String>getOrDefault(DiagnosisKeys.LLM_PLAN_HORIZON, "");
        if (!planHorizon.isBlank())
            full.append("[计划持仓周期: ").append(planHorizon)
                .append(" | 风格要求: ").append(investStyle.time().defaultHorizon()).append("]\n");
        String planRiskReward = ctx.<String>getOrDefault(DiagnosisKeys.LLM_PLAN_RISK_REWARD, "");
        Double rr = com.jujin.harness.diagnosis.dag.EvidencePrior.arithmeticRR(ctx);
        if (rr != null) {
            full.append("[风险收益比: 算术").append(String.format("%.1fx", rr))
                .append(planRiskReward.isBlank() ? "" : " | 模型自评" + planRiskReward).append("]\n");
        } else if (!planRiskReward.isBlank()) {
            full.append("[风险收益比: ").append(planRiskReward).append(" (算术式参数不齐)\n");
        }
        String planCatalysts = ctx.<String>getOrDefault(DiagnosisKeys.LLM_PLAN_CATALYSTS, "");
        if (!planCatalysts.isBlank())
            full.append("[计划催化事件: ").append(planCatalysts).append("]\n");
        appendSection(full, "交易方案", ctx.<String>getOrDefault(DiagnosisKeys.TRADER_PLAN, ""));
        appendContext(full, DebateSummarizer.summarizeRisk(ctx, RISK_ROUNDS, debateCompress));
        appendContext(full, DebateSummarizer.summarizeDebate(ctx,
            PipelineContract.debateRoundsOf(ctx), debateCompress));
        appendContext(full, AssumptionExtractor.buildContext(ctx));
        appendContext(full, DebateNeutral.buildContext(ctx));
        appendContext(full, CatalystHunter.buildContext(ctx));
        // Raw analyst reports — the PM must see primary judgements, not only the
        // manager's synthesis, and must be able to apply the style weights itself.
        // Clipped per report so the PM prompt stays within the model's context.
        appendContext(full, DebateBullBear.buildAnalystReportContextWeighted(ctx,
            PM_REPORT_HIGH_WEIGHT_CHARS, PM_REPORT_LOW_WEIGHT_CHARS));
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

    public void collectData(FlowContext ctx, Node node) {
        long t0 = System.nanoTime();

        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        LOG.info("Data collection starting for {}@{}", code, market);
        try {
            LocalDate btDate = ctx.getAs(DiagnosisKeys.BACKTEST_DATE);

            // 构建 StockIdentity（一次查表获取真实名称）
            var identity = dataService.resolveIdentity(code, market);
            String name = identity.name();

            // Create data session — anchors this diagnosis for on-demand analyst queries
            if (store != null) {
                ctx.put(DiagnosisKeys.DATA_SESSION, store.newSession(code, market, btDate));
                ctx.put(DiagnosisKeys.DATA_STORE, store);
            }

            // MarketDataFacade — 统一 StockIdentity 入口
            var bars = btDate != null
                ? klineRepo.query(code, market, btDate.minusDays(250), btDate)
                : dataService.getKLine(identity);
            ctx.put(DiagnosisKeys.NAME, name);
            ctx.put(DiagnosisKeys.BARS, bars);

            // StockInfo — 分类元数据注入管线
            ctx.put(DiagnosisKeys.STOCK_IDENTITY, identity);
            ctx.put(DiagnosisKeys.STOCK_INFO, dataService.getStockInfo(identity));

            // Snapshot live PE/PB for PM prompt
            if (btDate == null) {
                try {
                    var quote = dataService.getQuote(identity);
                    if (quote != null) {
                        if (quote.pe() != null) ctx.put(DiagnosisKeys.QUOTE_PE, quote.pe().toString());
                        if (quote.peTtm() != null) ctx.put(DiagnosisKeys.QUOTE_PE_TTM, quote.peTtm().toString());
                        if (quote.pb() != null) ctx.put(DiagnosisKeys.QUOTE_PB, quote.pb().toString());
                    }
                } catch (Exception e) {
                    LOG.debug("Quote PE/PB fetch failed: {}", e.getMessage());
                }
            }

            // Compute indicators (diagnosis concern, stays here)
            computeIndicators(ctx, bars, code);
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.NODE_COLLECT, name + " | K线: " + bars.size() + " 条", "neutral");
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.info("Data collection done for {}@{} (K-line: {} bars, {} ms)", code, market,
                bars.size(), elapsed);

        } catch (Exception e) {
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.error("Data collection failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(DiagnosisKeys.ERROR_COLLECT, e.getMessage());
            ctx.stop();
        }
    }

    private void computeIndicators(FlowContext ctx, List<? extends KLineBar> bars, String code) {
        if (bars.isEmpty()) return;
        var closes = new ArrayList<BigDecimal>();
        for (var kb : bars) closes.add(kb.close());
        ctx.put(DiagnosisKeys.VOLATILITY_METRICS, RiskMetrics.format(RiskMetrics.compute(closes)));
        var ts = TechnicalSummary.compute(bars);
        if (ts != null) ctx.put(DiagnosisKeys.TECHNICAL_SUMMARY, ts);
        var ws = TechnicalSummary.computeWeekly(bars);
        if (ws != null) ctx.put(DiagnosisKeys.WEEKLY_SUMMARY, ws);
        var ms = TechnicalSummary.computeMonthly(bars);
        if (ms != null) ctx.put(DiagnosisKeys.MONTHLY_SUMMARY, ms);
    }

    // ═══════════════════════════════════════════════════════════════
    // Quality Gate (P0)
    // ═══════════════════════════════════════════════════════════════

    /** Generate LLM reflection on a past decision given the actual outcome. */
    private String generateReflection(DiagnosisMemory.PastEntry e,
                                       double raw, Double alpha, int days,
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
                %s

                Produce a structured self-reflection as JSON:
                {
                  "llm_reflection_verdict": "correct" or "wrong",
                  "llm_reflection_thesis_breakdown": "<bullet points: each analyst thesis vs what actually happened>",
                  "llm_reflection_lessons": "<1-2 concrete, specific lessons for next time>",
                  "llm_reflection_confidence_delta": <integer -50 to +50, based on |originalConfidence - accuracy|>,
                  "llm_reflection_continuity": "<how this connects to previous reflection, or '' if first time>"
                }
                %sStock: %s | Decision: %s | Original confidence: %d%%
                Outcome after %d days: raw %+.1f%% | alpha %s

                Original reasoning (thesis + analyst reports):
                %s

                Analyst reports at decision time:
                %s
                %s
                """, com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh("交易复盘分析员，审视自己过去的决策（结果已知）"), styleNote, e.ticker(), e.decision(), e.confidence(), days, raw * 100, alpha == null ? "N/A" : String.format("%+.1f%%", alpha * 100),
                e.reasoning() != null && e.reasoning().length() > 500
                    ? e.reasoning().substring(0, 500) + "..." : e.reasoning(),
                e.reportsJson() != null ? e.reportsJson() : "(no analyst reports)",
                selfCritique);
            JsonObject r = fastLlm.chatStructured("Output valid JSON with structured reflection.", prompt);
            if (r == null) return "反思生成失败";
            String verdict = NodeOutput.nv(r, DiagnosisKeys.LLM_REFLECTION_VERDICT, "unknown");
            String breakdown = NodeOutput.nv(r, DiagnosisKeys.LLM_REFLECTION_THESIS_BREAKDOWN, "");
            String lessons = NodeOutput.nv(r, DiagnosisKeys.LLM_REFLECTION_LESSONS, "");
            String delta = r.get(DiagnosisKeys.LLM_REFLECTION_CONFIDENCE_DELTA) != null ? r.get(DiagnosisKeys.LLM_REFLECTION_CONFIDENCE_DELTA).toString() : "0";
            String continuity = NodeOutput.nv(r, DiagnosisKeys.LLM_REFLECTION_CONTINUITY, "");
            return String.format("""
                方向判断: %s
                收益: raw %+.1f%% | alpha %s | 持仓 %d天

                === 逐条验证 ===
                %s

                === 教训 ===
                %s

                置信度调整: %s 点
                %s
                """, verdict, raw * 100, alpha == null ? "N/A" : String.format("%+.1f%%", alpha * 100), days, breakdown, lessons, delta,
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

    /** 引擎求值 + 总预算：超时停整棵分支树（stop 是 run 级）并取消等待体。 */
    private void evalWithBudget(Graph graph, FlowContext ctx) {
        HttpLlmClient.setTokenBudget(diagnosisTokenBudget);
        long budgetMin = diagnosisTimeoutMin > 0 ? diagnosisTimeoutMin : 25;
        // 轮次 4 修复 #6：此前 try-with-resources 的 close() = awaitTermination(∞)——
        // eval 线程卡在不响应中断的点时请求线程会在预算超时后无限期挂住。
        // 改手动 shutdown + 有限等待（30s）。
        var oneShot = java.util.concurrent.Executors.newSingleThreadExecutor(
                r -> Thread.ofVirtual().name("diag-eval").unstarted(r));
        try {
            // MDC 接力: runGraph 调用线程的 diagId/code 必须传入 eval 线程,
            // 否则引擎主体(排他节点)与 fork 链全部丢归因 — token 账本/日志同受影响。
            var mdc = DiagnosticContext.snapshot();
            String diagId = DiagnosticContext.getDiagnosisId();
            DiagnosisRunGuard.arm(diagId, java.util.concurrent.TimeUnit.MINUTES.toMillis(budgetMin));
            var future = oneShot.submit(() -> {
                DiagnosticContext.restore(mdc);
                try {
                    engine.run(graph, ctx);
                    return null;
                } finally {
                    // 由真正跑 eval 的线程清理：父线程超时后不要提前清，否则被遗弃的
                    // 线程会失去 cancelled/deadline 信号，又继续重试请求。
                    DiagnosisRunGuard.clear(diagId);
                    DiagnosticContext.clear();
                }
            });
            try {
                future.get(budgetMin, java.util.concurrent.TimeUnit.MINUTES);
            } catch (java.util.concurrent.TimeoutException te) {
                ctx.stop();
                DiagnosisRunGuard.cancel(diagId);
                future.cancel(true);
                throw new IllegalStateException(
                    "diagnosis exceeded " + budgetMin + "min budget", te);
            } catch (InterruptedException ie) {
                ctx.stop();
                DiagnosisRunGuard.cancel(diagId);
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("diagnosis interrupted", ie);
            } catch (java.util.concurrent.ExecutionException ee) {
                Throwable c = ee.getCause();
                if (c instanceof RuntimeException re) throw re;
                if (c instanceof Error err) throw err;
                throw new IllegalStateException(c);
            }
        } finally {
            oneShot.shutdownNow();
            try {
                if (!oneShot.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    LOG.warn("diag-eval did not terminate within 30s after shutdownNow — abandoning");
                }
            } catch (InterruptedException ie2) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 决策链致命失败检查 — 返回首个致命错误描述，无则 null。
     * 角色分析师的 error_* 属可容忍软降级，不在此列。
     */
    private static String fatalError(FlowContext ctx) {
        for (var kv : new String[][]{
            {DiagnosisKeys.ERROR_COLLECT, "collect"}, {DiagnosisKeys.ERROR_PLAN, "plan"},
            {DiagnosisKeys.ERROR_TRADER, "trader"}, {DiagnosisKeys.ERROR_PM, "pm"},
            {DiagnosisKeys.ERROR_QUALITY_GATE, "quality_gate"}}) {
            Object v = ctx.getAs(kv[0]);
            if (v != null) return kv[1] + " failed: " + v;
        }
        if (ctx.isStopped()) return "pipeline stopped (unknown fatal node)";
        return null;
    }

    /** 无显式 style 参数时 runGraph 使用的默认投资风格 id（batch 路由查同日缓存需用它）。 */
    public String defaultStyleId() { return investStyle.id(); }

    /** 整跑墙钟预算（毫秒）。与 {@link #evalWithBudget} 的预算同一配置源。 */
    public long timeoutMs() {
        long min = diagnosisTimeoutMin > 0 ? diagnosisTimeoutMin : 25;
        return java.util.concurrent.TimeUnit.MINUTES.toMillis(min);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener) {
        return runGraph(code, market, graph, mode, listener, null);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride) {
        return runGraph(code, market, graph, mode, listener, investStyleOverride, null);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride,
                                     String accountId) {
        return runGraph(code, market, graph, mode, listener, investStyleOverride, accountId, null);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride,
                                     String accountId, String attachmentText) {
        return runGraph(code, market, graph, mode, listener, investStyleOverride, accountId,
            attachmentText, null);
    }

    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode,
                                     DiagnosisEvent.Listener listener, String investStyleOverride,
                                     String accountId, String attachmentText,
                                     AnalysisEvidencePack evidence) {
        long t0 = System.nanoTime();
        // Snapshot cumulative token counters so each run can log its own cost —
        // diagnosis spend was previously unobservable, which made "cheaper" claims
        // unverifiable.
        long promptTokensAtStart = HttpLlmClient.totalPromptTokens();
        long completionTokensAtStart = HttpLlmClient.totalCompletionTokens();
        String diagIdForTokens = null;

        // Canonicalize before the graph sees it so gateway `when` conditions
        // always match a branch (unknown/retired modes fall back to full).
        mode = PipelineContract.normalizeMode(mode);

        // Set diagnostic context for structured logging across all DAG nodes
        DiagnosticContext.set(code, market.name());
        diagIdForTokens = DiagnosticContext.getDiagnosisId();
        try {
            ensureEngineReady();
            FlowContext ctx = FlowContext.of();
            ctx.put(DiagnosisKeys.CODE, code); ctx.put(DiagnosisKeys.MARKET, market); ctx.put(DiagnosisKeys.MODE, mode);
            if (listener != null) ctx.put(DiagnosisKeys.LISTENER, listener);
            InvestStyleProfile activeStyle = investStyleOverride != null && !investStyleOverride.isBlank()
                ? InvestStyleProfile.of(investStyleOverride) : investStyle;
            ctx.put(DiagnosisKeys.INVEST_STYLE_CTX, activeStyle.toContext());
            ctx.put(DiagnosisKeys.INVEST_STYLE_ID, activeStyle.id());
            if (accountId != null && !accountId.isBlank()) ctx.put(DiagnosisKeys.ACCOUNT_ID, accountId);
            if (attachmentText != null && !attachmentText.isBlank())
                ctx.put(DiagnosisKeys.ATTACHMENT_CONTEXT, attachmentText);
            if (evidence != null) ctx.put(DiagnosisKeys.ANALYSIS_EVIDENCE, evidence);
            // Effective round count drives the DAG's debate_rounds gates.
            ctx.put(PipelineContract.DEBATE_ROUNDS_KEY, effectiveDebateRounds());

            if (eventBus != null)
                eventBus.publishEvent(new NotificationEvent.DiagnosisStarted(code, market.name()));

            if (eventBus != null)
                eventBus.publishEvent(new MetricEvent.DiagnosisStarted(code, market.name(), mode));

            if (memory != null) memory.getPending(code).ifPresent(pending -> {
                try {
                    resolvePending(code, market, pending, pending.investStyle());
                } catch (Exception e) {
                    LOG.warn("Reflection resolve failed for {}: {}", code, e.getMessage());
                }
            });

            try {
                evalWithBudget(graph, ctx);
            } catch (Exception e) {
                long durationMs = (System.nanoTime() - t0) / 1_000_000;
                LOG.error("Diagnosis failed for {} after {} ms", code, durationMs, e);
                if (eventBus != null) {
                    eventBus.publishEvent(new NotificationEvent.DiagnosisFailed(code, e.getMessage()));
                    eventBus.publishEvent(new MetricEvent.DiagnosisFailure(code, market.name(), e.getMessage()));
                }
                throw e;
            }
            // ── 致命失败护栏（审计 2026-09）──────────────────────────
            // collect/plan/trader 失败会 ctx.stop()，但 freeway-flow 的 stop 语义是"eval
            // 正常返回"——旧实现在此照常 buildResult：缺失键全部取默认值，一次数据源故障
            // 伪装成合法 HOLD 被缓存 + 写决策记忆 + SSE 报绿。凡决策链节点带 error_* 或
            // 管线被 stop，本次 run 一律按失败抛出：不发 result 事件、不落缓存、不写记忆。
            String fatal = fatalError(ctx);
            if (fatal != null) {
                long durationMs = (System.nanoTime() - t0) / 1_000_000;
                LOG.error("Diagnosis aborted for {} after {} ms: {}", code, durationMs, fatal);
                if (eventBus != null) {
                    eventBus.publishEvent(new NotificationEvent.DiagnosisFailed(code, fatal));
                    eventBus.publishEvent(new MetricEvent.DiagnosisFailure(code, market.name(), fatal));
                }
                throw new IllegalStateException("diagnosis aborted: " + fatal);
            }
            var result = buildResult(code, ctx, mode);
            // result 事件由 DiagnosisRunService 在账本落盘后发出——否则浏览器
            // 收到 result 立刻回调 /api/chat/diagnosis 时，store.save 可能尚未执行。
            if (memory != null && result != null) memory.markPending(code, activeStyle.id(), market, result);
            // 路线 B 阶段 3：结论接验证闭环（失效条件→验证单 + 价格型自动预警）
            if (result != null && diagnosisCloser != null) {
                diagnosisCloser.closeOut(code,
                    result.tickerName(), activeStyle.id(),
                    result.decision() != null ? result.decision().name() : "HOLD",
                    result.confidence() != null ? result.confidence().intValue() : 0,
                    result.invalidation(), ctx.getAs(DiagnosisKeys.ACCOUNT_ID));
            }
            // 路线 B 记忆机制：诊断完成后自动写 stock 认知 + digest 摘要
            if (result != null && memoryStore != null) {
                try {
                    var reasoning = result.reasoning() != null ? result.reasoning() : "";
                    memoryStore.write("stock", "stock_" + code + "_" + activeStyle.id(),
                        (result.tickerName() != null ? result.tickerName() : code) + " " + result.decision(),
                        reasoning, Math.min(6, Math.max(1,
                            result.confidence() != null ? result.confidence().intValue() / 10 : 5)),
                        activeStyle.id());
                    memoryStore.write("digest", "digest_" + code + "_" + result.date(),
                        code + " " + result.date() + " " + result.decision(),
                        reasoning.length() > 500 ? reasoning.substring(0, 500) : reasoning,
                        3, activeStyle.id());
                } catch (Exception e) {
                    LOG.warn("记忆写入失败 {}: {}", code, e.getMessage());
                }
            }

            long durationMs = (System.nanoTime() - t0) / 1_000_000;
            if (eventBus != null && result != null) {
                eventBus.publishEvent(new NotificationEvent.DiagnosisDone(code, market.name(),
                        result.decision().name(),
                        result.confidence() != null ? result.confidence().intValue() : 0,
                        result.position() != null ? result.position().intValue() : 0));
                eventBus.publishEvent(new MetricEvent.DiagnosisSuccess(code, market.name(), durationMs));
            }
            // token 归因（审计 5.2）：优先本 run 账（并发 run 互不串数）；进程差值仅兜底。
            var runTok = HttpLlmClient.drainRunTokens(diagIdForTokens);
            long promptTok = runTok != null ? runTok[0]
                : HttpLlmClient.totalPromptTokens() - promptTokensAtStart;
            long completionTok = runTok != null ? runTok[1]
                : HttpLlmClient.totalCompletionTokens() - completionTokensAtStart;
            LOG.info("Diagnosis complete for {}: decision={} confidence={} position={}% elapsed={}ms "
                    + "mode={} llmCalls={} tokens(prompt={} completion={} total={})",
                code, result.decision(), result.confidence(), result.position(), durationMs, mode,
                runTok != null ? runTok[2] : -1,
                promptTok, completionTok, promptTok + completionTok);
            return result;
        } finally {
            // 轮次 4 修复 #2：失败路径（数据源故障/fatal 护栏/超时/预算超限）此前不 drain
            // RUN_TOKENS——static map 条目按进程生命周期泄漏；drain 幂等，成功路径已取走
            // 时此处 no-op
            HttpLlmClient.drainRunTokens(diagIdForTokens);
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
        return diagnose(ticker, market, listener, investStyleOverride, null);
    }

    /** accountId 非空时随 run 写入 FlowContext（长期记忆按账户召回；null/blank = 账户并集口径）。 */
    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener,
                                     String investStyleOverride, String accountId) {
        return diagnose(ticker, market, listener, investStyleOverride, accountId, null);
    }

    /** attachmentText = 附件抽取文本（深度诊断带报告）；null = 无附件。 */
    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener,
                                     String investStyleOverride, String accountId,
                                     String attachmentText) {
        return diagnose(ticker, market, listener, investStyleOverride, accountId,
            attachmentText, null);
    }

    public DiagnosisResult diagnose(String ticker, Market market,
                                     DiagnosisEvent.Listener listener,
                                     String investStyleOverride, String accountId,
                                     String attachmentText, AnalysisEvidencePack evidence) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) style={} attachments={}", ticker, code,
            investStyleOverride != null ? investStyleOverride : investStyle.id(),
            attachmentText != null && !attachmentText.isBlank());
        return runGraph(code, market, buildGraph(), "full", listener, investStyleOverride,
            accountId, attachmentText, evidence);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 3: Three-way Risk Debate (cycling)
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // Phase 4: Final PM with Position
    // ═══════════════════════════════════════════════════════════════

    public void finalDecide(FlowContext ctx, Node node) {
        long t0 = System.nanoTime();

        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        String code = ctx.getAs(DiagnosisKeys.CODE);
        LOG.info("PM final decision starting for {}@{}", code, market);
        try {
            String styleCtx = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_CTX, investStyle.toContext());
            // Resolve from ctx, not the injected field: a per-run investStyle override
            // (API ?investStyle=…) is written to ctx by runGraph. Using the field here
            // would make the PM prompt, the style context, and the position cap disagree.
            InvestStyleProfile activeStyle = InvestStyleProfile.of(
                ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, investStyle.id()));
            String pmInput = styleCtx + "\n\n" + buildFinalDecisionInput(ctx);
            LOG.info("PM input context: {} chars, ~{} tokens",
                pmInput.length(), TokenEstimator.estimate(pmInput));
            JsonObject d = thinkingLlm.chatStructured(
                DiagnosisPrompts.pm(market, activeStyle.id()), pmInput);
            // G3: 宽容数值契约 — "75%"/"85.5"/变体档位不再炸整跑; 无法识别的档位
            // 显式记降级而不是静默吞成 HOLD。
            String rawDec = NodeOutput.nv(d, DiagnosisKeys.LLM_PM_DECISION, "");
            var tier = DiagnosisResult.Decision.fromLlm(rawDec);
            if (tier == null) {
                LOG.warn("PM for {} returned unrecognised tier \"{}\" — HOLD recorded as degraded",
                    code, rawDec);
                ctx.put(DiagnosisKeys.error("pm_tier"), "非法决策档位: " + rawDec);
                tier = DiagnosisResult.Decision.HOLD;
            }
            String dec = tier.name();
            String reason = NodeOutput.nv(d, DiagnosisKeys.LLM_PM_REASONING, "");
            int confidence = com.jujin.harness.diagnosis.dag.LlmNumberParser
                .parseInt(d.get(DiagnosisKeys.LLM_PM_CONFIDENCE), 50, 1, 100);
            int pos = com.jujin.harness.diagnosis.dag.LlmNumberParser
                .parseInt(d.get(DiagnosisKeys.LLM_PM_POSITION), 0, 0, 100);

            // ── Code-level safety cap: philosophy position limit is a HARD constraint
            int maxPct = activeStyle.risk().maxPositionPct();
            if (pos > maxPct) {
                LOG.warn("PM position {}%% exceeds philosophy limit {}%% for {} — clamping",
                    pos, maxPct, activeStyle.id());
                pos = maxPct;
            }
            // ── Decision/position coherence: a bearish call must not carry a large position
            pos = enforceDecisionPositionCoherence(code, dec, pos, confidence, activeStyle.id());
            com.jujin.harness.diagnosis.dag.EvidencePrior.checkDivergence(ctx, code, tier);

            // Extended decision contract — the parts that make the call auditable
            // （键名经 KEY 常量——此前消费侧字面量与 prompt 侧文本两份无校验）
            String keyFactor = NodeOutput.nv(d, DiagnosisKeys.LLM_PM_KEY_FACTOR, "");
            String dissentRuling = NodeOutput.nv(d, DiagnosisKeys.LLM_PM_DISSENT_RULING, "");
            String invalidation = NodeOutput.nv(d, DiagnosisKeys.LLM_PM_INVALIDATION, "");
            String confidenceBasis = NodeOutput.nv(d, DiagnosisKeys.LLM_PM_CONFIDENCE_BASIS, "");
            if (invalidation.isBlank()) {
                LOG.warn("PM for {} produced no invalidation condition — decision is not falsifiable", code);
            }

            ctx.put(DiagnosisKeys.PM_DECISION, dec);
            ctx.put(DiagnosisKeys.PM_CONFIDENCE, String.valueOf(confidence));
            ctx.put(DiagnosisKeys.PM_REASONING, reason);
            NodeOutput.put(ctx, "pm", reason,
                "BUY".equals(dec) ? "bullish" : "SELL".equals(dec) ? "bearish" : "neutral");
            ctx.put(DiagnosisKeys.PM_POSITION, String.valueOf(pos));
            ctx.put(DiagnosisKeys.PM_KEY_FACTOR, keyFactor);
            ctx.put(DiagnosisKeys.PM_DISSENT_RULING, dissentRuling);
            ctx.put(DiagnosisKeys.PM_INVALIDATION, invalidation);
            ctx.put(DiagnosisKeys.PM_CONFIDENCE_BASIS, confidenceBasis);
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.info("PM decision for {}: {} (conf={}%, pos={}%, {} ms)",
                code, dec, confidence, pos, elapsed);

        } catch (Exception e) {
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.error("PM failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(DiagnosisKeys.PM_DECISION, "HOLD");
            ctx.put(DiagnosisKeys.PM_CONFIDENCE, "50");
            ctx.put(DiagnosisKeys.PM_REASONING, "异常: " + e.getMessage());
            ctx.put(DiagnosisKeys.PM_POSITION, "0");
            ctx.put(DiagnosisKeys.PM_KEY_FACTOR, "");
            ctx.put(DiagnosisKeys.PM_DISSENT_RULING, "");
            ctx.put(DiagnosisKeys.PM_INVALIDATION, "");
            ctx.put(DiagnosisKeys.PM_CONFIDENCE_BASIS, "");
            ctx.put(DiagnosisKeys.ERROR_PM, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Result assembly
    // ═══════════════════════════════════════════════════════════════

    // ── Helpers ───────────────────────────────────────────────────

    // ── Plan / Trader / PM prompts ─────────────────────────

    public void qualityGate(FlowContext ctx, Node node) {
        long t0 = System.nanoTime();

        try {
            String code = ctx.getAs(DiagnosisKeys.CODE);
            Market market = ctx.getAs(DiagnosisKeys.MARKET);
            LOG.info("Quality gate running for {}@{}", code, market);

            var snapshot = qualityGateService.assess(ctx, AnalystRegistry.ALL, code);
            ctx.put(DiagnosisKeys.QUALITY_SUMMARY, snapshot.summary());
        NodeOutput.put(ctx, "quality_gate",
                (7 - snapshot.failCount()) + "/7 通过, " + snapshot.totalChars() + " chars",
                snapshot.failCount() == 0 ? "bullish" : snapshot.failCount() <= 2 ? "neutral" : "bearish");
            ctx.put(DiagnosisKeys.QUALITY_FAILURE_COUNT, snapshot.failCount());
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.info("Quality gate done for {}: {}/7 passing, {} chars ({} ms)", code, 7 - snapshot.failCount(), snapshot.totalChars(), elapsed);
            int abortAt = Math.max(1, Math.min(7, qualityAbortFailures));
            if (snapshot.failCount() >= abortAt) {
                String abort = "quality gate: " + snapshot.failCount()
                    + "/7 analyst reports failed hard checks — abort before manager";
                ctx.put(DiagnosisKeys.ERROR_QUALITY_GATE, abort);
                LOG.error("Quality gate aborted diagnosis for {}: {}", code, abort);
                ctx.stop();   // fatalError() 在 eval 返回后把 ERROR_QUALITY_GATE 判为致命
            }

        } catch (Exception e) {
            LOG.error("Quality gate failed: {}", e.getMessage(), e);
            NodeOutput.put(ctx, "quality_gate", "质量门控异常: " + e.getMessage(), "neutral");
            ctx.put(DiagnosisKeys.ERROR_QUALITY_GATE, e.getMessage());
            ctx.stop();   // quality gate 自身异常同样 fatal，不再继续花 LLM 调用
        }
    }

    public void makePlan(FlowContext ctx, Node node) {
        long t0 = System.nanoTime();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        LOG.info("Investment plan starting for {}", code);

        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        String debate = buildPlanContext(ctx);
        try {
            // 从 ctx 解析本次运行的风格（API ?investStyle= 覆盖 > 注入默认），
            // prompt 静态段里的止损容差/持仓周期必须与它一致
            String activeStyleId = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, investStyle.id());
            String styleCtx = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_CTX, investStyle.toContext());
            JsonObject plan = deepLlm.chatStructured(
                DiagnosisPrompts.plan(market, activeStyleId), styleCtx + "\n\n" + debate);
            if (plan == null) throw new Exception("LLM returned null");
            String ip = NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN, "投资计划生成失败");
            ctx.put(DiagnosisKeys.INVESTMENT_PLAN, ip);
            // Structured plan fields — consumed by Trader, DebateRisk, PM
            ctx.put(DiagnosisKeys.LLM_PLAN_ENTRY_RANGE, NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN_ENTRY_RANGE, ""));
            ctx.put(DiagnosisKeys.LLM_PLAN_STOP_LOSS, NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN_STOP_LOSS, ""));
            ctx.put(DiagnosisKeys.LLM_PLAN_TARGET, NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN_TARGET, ""));
            ctx.put(DiagnosisKeys.LLM_PLAN_HORIZON, NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN_HORIZON, "中期"));
            ctx.put(DiagnosisKeys.LLM_PLAN_RISK_REWARD, NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN_RISK_REWARD, "中性"));
            // Catalysts arrive as a JSON array of strings — join for prompt readability
            Object rawCatalysts = plan.get(DiagnosisKeys.LLM_PLAN_CATALYSTS);
            if (rawCatalysts instanceof com.jujin.freeway.commons.json.JsonArray arr) {
                var parts = new ArrayList<String>();
                for (int i = 0; i < arr.size(); i++) {
                    String c = arr.getString(i);
                    if (c != null && !c.isBlank()) parts.add(c.strip());
                }
                if (!parts.isEmpty())
                    ctx.put(DiagnosisKeys.LLM_PLAN_CATALYSTS, String.join("; ", parts));
            } else if (rawCatalysts != null) {
                ctx.put(DiagnosisKeys.LLM_PLAN_CATALYSTS, rawCatalysts.toString());
            }
            NodeOutput.put(ctx, "plan", ip,
                NodeOutput.nv(plan, DiagnosisKeys.LLM_PLAN_OVERALL_BIAS, "neutral"));
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.info("Investment plan done for {} ({} ms)", code, elapsed);

        } catch (Exception e) {
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.error("Investment plan failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(DiagnosisKeys.INVESTMENT_PLAN, "投资计划生成失败: " + e.getMessage());
            ctx.put(DiagnosisKeys.ERROR_PLAN, e.getMessage());
            ctx.stop();
        }
    }

    public void trade(FlowContext ctx, Node node) {
        long t0 = System.nanoTime();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        LOG.info("Trader starting for {}", code);

        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        String styleCtx = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_CTX, investStyle.toContext());
        String activeStyleId = ctx.<String>getOrDefault(DiagnosisKeys.INVEST_STYLE_ID, investStyle.id());
        String planCtx = styleCtx + "\n\n" + buildTraderInput(ctx);
        try {
            JsonObject tr = fastLlm.chatStructured(DiagnosisPrompts.trader(market, activeStyleId), planCtx);
            if (tr == null) throw new Exception("LLM returned null");
            String tp = NodeOutput.nv(tr, DiagnosisKeys.LLM_TRADER_STRATEGY, "交易方案生成失败");
            ctx.put(DiagnosisKeys.TRADER_PLAN, tp);
            NodeOutput.put(ctx, "trader", tp, "neutral");
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.info("Trader done for {} ({} ms)", code, elapsed);

        } catch (Exception e) {
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            LOG.error("Trader failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(DiagnosisKeys.TRADER_PLAN, "交易方案生成失败: " + e.getMessage());
            ctx.put(DiagnosisKeys.ERROR_TRADER, e.getMessage());
            ctx.stop();
        }
    }
}
