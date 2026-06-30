package com.jujin.agent.analysis;

import com.jujin.agent.analysis.DiagnosisResult.AnalystReport;
import com.jujin.agent.analysis.DiagnosisResult.Decision;
import com.jujin.agent.data.*;
import com.jujin.agent.analysis.analyst.*;
import com.jujin.agent.analysis.debate.BullBearDebate;
import com.jujin.agent.analysis.debate.DebateSummarizer;
import com.jujin.agent.analysis.debate.NeutralDebate;
import com.jujin.agent.analysis.debate.Observer;
import com.jujin.agent.analysis.debate.RiskDebate;
import com.jujin.agent.analysis.manager.ResearchManager;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.indicator.RiskMetrics;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.agent.data.model.DataCategory;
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
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Multi-market stock diagnosis as a freeway-flow DAG.
 *
 * <pre>
 * Collect → fork(PARALLEL) 7 analysts → join(PARALLEL) → QualityGate → Manager
 *   → Bull0 → Bear0 → Bull1 → Bear1 → Bull2 → Bear2  (3 rounds)
 *   → [NeutralDebate]  (configurable, evaluates debate quality)
 *   → Plan → Trader
 *   → riskAgg0 → riskCon0 → riskNeu0 → riskAgg1 → riskCon1 → riskNeu1  (N rounds)
 *   → PM(position + decision)
 * </pre>
 */
public final class AnalyseGraph {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyseGraph.class);
    private final int debateRounds, riskRounds;
    private final LlmClient fastLlm, deepLlm;
    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final PhilosophyProfile philosophy;
    private final DiagnosisMemory memory;
    private final KlineStore klineRepo;
    private final DataFeed dataFeed;
    private final EventBus eventBus;
    private volatile List<DataItem> lastDataItems;

    // ── Extracted analysts / manager ──────────────────────
    private final MarketAnalyst marketAnalyst;
    private final FundamentalsAnalyst fundamentalsAnalyst;
    private final SentimentAnalyst sentimentAnalyst;
    private final NewsAnalyst newsAnalyst;
    private final PolicyAnalyst policyAnalyst;
    private final LockupAnalyst lockupAnalyst;
    private final HotMoneyAnalyst hotMoneyAnalyst;
    private final ResearchManager researchManager;
    private final BullBearDebate debateManager;
    private final RiskDebate riskDebate;
    private final NeutralDebate neutralDebate;
    private final Observer observer;
    private final AssumptionExtractor assumptionExtractor;
    private final CatalystHunter catalystHunter;
    private final boolean enableNeutralDebate;
    private final boolean enableObserver;

    public AnalyseGraph(@Inject("fast") LlmClient fastLlm,
                        @Inject("deep") LlmClient deepLlm,
                        DataFeed dataFeed,
                        NewsClient newsClient, FundFlowClient fundFlowClient,
                        DiagnosisMemory memory, KlineStore klineRepo,
                        @Value("${DIAGNOSIS_DEBATE_ROUNDS:3}") int debateRounds,
                        @Value("${DIAGNOSIS_RISK_ROUNDS:2}") int riskRounds,
                        @Value("${DIAGNOSIS_NEUTRAL_DEBATE:false}") boolean enableNeutralDebate,
                        @Value("${DIAGNOSIS_OBSERVER:false}") boolean enableObserver,
                        EventBus eventBus) {
        this.fastLlm = fastLlm;
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        // Resolve investment philosophy from env (default: value contrarian)
        String philId = System.getenv().getOrDefault("AGENT_PHILOSOPHY",
            System.getProperty("AGENT_PHILOSOPHY", "valueContrarian"));
        this.philosophy = PhilosophyProfile.of(philId);
        this.memory = memory;
        this.klineRepo = klineRepo;
        this.dataFeed = dataFeed;
        this.debateRounds = debateRounds;
        this.riskRounds = riskRounds;
        this.eventBus = eventBus;

        this.marketAnalyst = new MarketAnalyst(fastLlm, memory);
        this.fundamentalsAnalyst = new FundamentalsAnalyst(fastLlm, memory, newsClient);
        this.sentimentAnalyst = new SentimentAnalyst(fastLlm, memory, newsClient);
        this.newsAnalyst = new NewsAnalyst(fastLlm, memory, newsClient);
        this.policyAnalyst = new PolicyAnalyst(fastLlm, memory, newsClient);
        this.lockupAnalyst = new LockupAnalyst(fastLlm, memory, newsClient);
        this.hotMoneyAnalyst = new HotMoneyAnalyst(fastLlm, memory, newsClient);
        this.researchManager = new ResearchManager(deepLlm, newsClient, fundFlowClient, memory);
        this.debateManager = new BullBearDebate(fastLlm, memory, debateRounds);
        this.riskDebate = new RiskDebate(fastLlm, memory, riskRounds);
        this.neutralDebate = new NeutralDebate(deepLlm, memory);
        this.observer = new Observer(deepLlm, memory);
        this.assumptionExtractor = new AssumptionExtractor(fastLlm);
        this.catalystHunter = new CatalystHunter(deepLlm, newsClient);
        this.enableNeutralDebate = enableNeutralDebate;
        this.enableObserver = enableObserver;
    }

    /**
     * Expose last fetched data items for debug endpoint.
     */
    public List<DataItem> getLastDataItems() {
        return lastDataItems != null ? lastDataItems : List.of();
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
        LocalDate decisionDate = LocalDate.parse(pending.date());
        final BigDecimal priceNow = fetchCurrentPrice(code, market);
        final BigDecimal priceThen = fetchPriceAtDate(code, market, decisionDate);
        if (priceNow == null || priceThen == null || priceThen.signum() == 0) return;

        double rawReturn = priceNow.subtract(priceThen)
            .divide(priceThen, 4, RoundingMode.HALF_UP).doubleValue();
        double alphaReturn = rawReturn - fetchBenchmarkReturn(market, decisionDate);
        int holdingDays = (int) ChronoUnit.DAYS.between(decisionDate, LocalDate.now());

        try {
            String reflection = generateReflection(pending, rawReturn, alphaReturn, holdingDays,
                memory != null ? memory.getLastReflection(code) : null);
            memory.resolve(code, new DiagnosisMemory.Outcome(rawReturn, alphaReturn, holdingDays, reflection));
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

    private static String planPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s investment strategist. CURRENT MARKET PRICE and key
        technical levels are provided above. YOUR PLAN MUST BE BASED ON
        THE CURRENT PRICE provided, not prices from debate text.

        Include:
        - Entry price range (near current price and support level)
        - Stop loss level (below key support, realistic 5-10%% loss)
        - Target price (realistic upside based on valuation/technicals)
        - Time horizon: short <2w | medium 1-3m | long 6m+
        - Key catalysts that trigger entry or exit
        - Risk/reward ratio

        Output strictly valid JSON:
        {"plan":"<detailed plan in Chinese>","entry_range":"<range>","stop_loss":"<price>","target":"<price>","horizon":"短期|中期|长期","catalysts":["c1","c2"],"risk_reward":"有利|中性|不利","overall_bias":"bullish|neutral|bearish"}
        """.formatted(label);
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
                resolvePending(entry.ticker(), market, entry);
                count++;
            } catch (Exception e) {
                LOG.warn("Auto-reflect failed for {}: {}", entry.ticker(), e.getMessage());
            }
        }
        if (count > 0) LOG.info("Auto-reflect resolved {} pending entries", count);
    }

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN, null); }

    /** Medium diagnosis: light + 1 round debate + PM. 12 nodes, ~3 min. */
    public DiagnosisResult diagnoseMedium(String ticker, Market market) {
        return diagnoseMedium(ticker, market, null);
    }

    /**
     * Medium diagnosis with SSE listener.
     */
    public DiagnosisResult diagnoseMedium(String ticker, Market market,
                                          DiagnosisEvent.Listener listener, String philosophyOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting MEDIUM diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, buildMediumGraph(), "medium", listener, philosophyOverride);
    }

    public DiagnosisResult diagnoseMedium(String ticker, Market market,
                                          DiagnosisEvent.Listener listener) {
        return diagnoseMedium(ticker, market, listener, null);
    }

    /** Lightweight diagnosis: analysts + Manager only. 8 nodes, ~2 min. */
    public DiagnosisResult diagnoseLight(String ticker, Market market) {
        return diagnoseLight(ticker, market, null);
    }

    /**
     * Lightweight diagnosis with SSE listener.
     */
    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener, String philosophyOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting LIGHT diagnosis for {} ({})", ticker, code);
        return runGraph(code, market, buildLightGraph(), "light", listener, philosophyOverride);
    }

    public DiagnosisResult diagnoseLight(String ticker, Market market,
                                         DiagnosisEvent.Listener listener) {
        return diagnoseLight(ticker, market, listener, null);
    }

    /** Common graph execution + result building. */
    private DiagnosisResult runGraph(String code, Market market, Graph graph, String mode) {
        return runGraph(code, market, graph, mode, null);
    }

    private static String traderPrompt(Market m) {
        return switch (m) {
            case CN -> """
            You are an A-share trader. Convert the investment plan into an executable
            trading strategy with the following constraints:

            A-share trading rules:
            - T+1: Stocks bought today cannot be sold until next trading day
            - Price limits: Main board \u00b110%%, STAR/ChiNext \u00b120%%, BJSE \u00b130%%
            - Lot size: 100 shares per lot, increments of 100
            - Fees: stamp duty 0.05%% (sell only), commission ~0.025%%
            - Auction: 9:15-9:25 opening call, 9:30-11:30 / 13:00-15:00 continuous

            Strategy: split entry, stagger across price zones, gap-down at open = skip.

            Output as JSON: {"strategy":"<detailed plan in Chinese>",
            "entry_method":"一次性|分批3次|分批5次","entry_timing":"开盘竞价|盘中回踩|尾盘|次日",
            "max_position":"<shares in lots>","stop_loss_action":"集合竞价止损|盘中破位止损|收盘确认止损",
            "constraints":["T+1","10%%涨跌停","100股/手"],
            "preMarketNotes":"<pre-market notes in Chinese>"}
            """;
            case US, HK -> """
            You are a %s trader. Convert the investment plan into an executable
            trading strategy.

            Trading rules: T+0 available, no price limits, fractional shares,
            extended hours trading (pre-market + after-hours).
                    Watch overnight gap risk — check if pre-market volume confirms direction.

            Output as JSON: {"strategy":"<detailed plan in Chinese>",
            "entry_method":"一次性|分批3次|分批5次","entry_timing":"开盘|盘中回踩|尾盘|盘前/盘后",
            "max_position":"<shares or %%>","stop_loss_action":"盘中破位止损|收盘确认止损|条件单止损",
            "constraints":["T+0","无涨跌停","碎股支持"],
            "preMarketNotes":"<pre-market notes in Chinese>"}
            """.formatted(MarketLabels.marketLabel(m));
        };
    }

    /** Shared graph prefix: start → collect → 7 analysts → join → qualityGate. */
    private void buildCoreGraph(Object spec) {
        var s = (com.jujin.freeway.flow.GraphSpec) spec;
        s.addStart("s").linkAdd("collect");
        s.addActivity("collect").task("@collect").linkAdd("fork");
        var fork = s.addParallel("fork");
        for (var a : AnalystRegistry.ALL) fork.linkAdd(a.role());
        for (var a : AnalystRegistry.ALL)
            s.addActivity(a.role()).task("@" + a.role()).linkAdd("join");
        s.addParallel("join").linkAdd("quality_gate");
        s.addActivity("quality_gate").task("@quality_gate").linkAdd("manager");
    }

    /** Assumptions + catalyst run AFTER manager so they can consume the investment thesis. */
    private void chainPostManager(com.jujin.freeway.flow.GraphSpec spec) {
        spec.addActivity("manager").task("@manager").linkAdd("assumptions");
        spec.addActivity("assumptions").task("@assumptions").linkAdd("catalyst");
    }

    /** Build medium graph: core + assumptions + catalyst + 1 debate round. */
    private Graph buildMediumGraph() {
        return Graph.create("stock-diagnosis-medium", spec -> {
            buildCoreGraph(spec);
            chainPostManager(spec);
            spec.addActivity("catalyst").task("@catalyst").linkAdd("bull-0");
            spec.addActivity("bull-0").task("@bull-0").linkAdd("bear-0");
            spec.addActivity("bear-0").task("@bear-0").linkAdd("pm");
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });
    }

    /** Build a lightweight graph: core + assumptions + catalyst + pm. */
    private Graph buildLightGraph() {
        return Graph.create("stock-diagnosis-light", spec -> {
            buildCoreGraph(spec);
            chainPostManager(spec);
            spec.addActivity("catalyst").task("@catalyst").linkAdd("pm");
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });
    }

    // mode: "light" | "medium" | "full"
    private DiagnosisResult buildResult(String code, FlowContext ctx, String mode) {
        boolean isLight = "light".equals(mode);
        boolean isFull = "full".equals(mode);

        Decision dec = switch (ctx.<String>getOrDefault(KEY.DECISION, "HOLD").toUpperCase()) {
            case "BUY" -> Decision.BUY; case "OVERWEIGHT" -> Decision.OVERWEIGHT;
            case "UNDERWEIGHT" -> Decision.UNDERWEIGHT; case "SELL" -> Decision.SELL;
            default -> Decision.HOLD;
        };
        List<AnalystReport> reports = new ArrayList<>();
        for (var a : AnalystRegistry.ALL) {
            reports.add(new AnalystReport(a.role(),
                NodeOutput.output(ctx, a.role()),
                NodeOutput.sentiment(ctx, a.role())));
        }

        // Synthesis sections — same for all modes
        StringBuilder synthSections = new StringBuilder();
        String asCtx = AssumptionExtractor.buildContext(ctx);
        if (!asCtx.isBlank()) synthSections.append(asCtx).append("\n");
        if (enableNeutralDebate) {
            String neuCtx = NeutralDebate.buildContext(ctx);
            if (!neuCtx.isBlank()) synthSections.append(neuCtx).append("\n");
        }
        if (enableObserver) {
            String obsCtx = Observer.buildContext(ctx);
            if (!obsCtx.isBlank()) synthSections.append(obsCtx).append("\n");
        }
        String catCtx = CatalystHunter.buildContext(ctx);
        if (!catCtx.isBlank()) synthSections.append(catCtx).append("\n");

        // Debate summary — light has none, medium has 1 round, full has all
        StringBuilder debateAll = new StringBuilder();
        debateAll.append(synthSections);
        if (!isLight) {
            for (int r = 0; r < debateRounds; r++) {
                String ba = ctx.<String>getAs("bull-" + r + "-argument");
                String bea = ctx.<String>getAs("bear-" + r + "-argument");
                if (ba != null || bea != null) {
                    debateAll.append("第").append(r + 1).append("轮:\n");
                    debateAll.append("多方: ").append(ba).append("\n");
                    debateAll.append("空方: ").append(bea != null ? bea : "无").append("\n\n");
                }
            }
        }
        String debateText = debateAll.length() > synthSections.length()
            ? debateAll.toString() : synthSections + "(浅度诊断)";

        // Risk debate — full mode only
        StringBuilder riskSummary = new StringBuilder();
        if (isFull) {
            for (int r = 0; r < riskRounds; r++) {
                riskSummary.append("第").append(r + 1).append("轮:\n");
                riskSummary.append("激进: ").append(ctx.<String>getOrDefault("risk-aggressive-" + r + "-argument", "")).append("\n");
                riskSummary.append("保守: ").append(ctx.<String>getOrDefault("risk-conservative-" + r + "-argument", "")).append("\n");
                riskSummary.append("中性: ").append(ctx.<String>getOrDefault("risk-neutral-" + r + "-argument", "")).append("\n\n");
            }
        }

        // Plan/trader — light mode has none
        String plan = isLight ? "" : ctx.<String>getOrDefault(KEY.INVESTMENT_PLAN, "");
        String trader = isLight ? "" : ctx.<String>getOrDefault(KEY.TRADING_PLAN, "");
        BigDecimal pos = isLight ? BigDecimal.ZERO
            : new BigDecimal(ctx.<String>getOrDefault(KEY.POSITION, "0"));

        return new DiagnosisResult(code, ctx.getAs(KEY.NAME), LocalDate.now().toString(),
            dec, new BigDecimal(ctx.<String>getOrDefault(KEY.CONFIDENCE, "50")),
            ctx.<String>getOrDefault(KEY.REASONING, ""),
            reports, debateText, plan, trader, riskSummary.toString(), pos);
    }
    public DiagnosisResult diagnose(String ticker, Market market) {
        return diagnose(ticker, market, null);
    }

    /** Run diagnosis as-of a historical date (for backtest). */
    public DiagnosisResult diagnoseWithDate(String ticker, Market market, LocalDate backtestDate) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting backtest diagnosis for {} ({}) as-of {}", ticker, code, backtestDate);
        FlowDriver driver = FlowDriverDefault.builder()
            .container(this::resolveTask)
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        FlowEngine engine = FlowEngine.newInstance(driver);
        FlowContext ctx = FlowContext.of();
        ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market);
        ctx.put(KEY.BACKTEST_DATE, backtestDate);
        ctx.put("philosophyContext", philosophy.toContext());
        engine.eval(buildGraph(), ctx);
        DiagnosisCheckpoint.clear(code, market);
        return buildResult(code, ctx, "full");
    }

    private static String pmPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        String currency = MarketLabels.currencyLabel(m);
        return """
        You are a senior portfolio manager for %s. Review the complete analysis:
        - Analyst reports and investment thesis
        - Multi-round bull-bear debate
        - Trading plan with market constraints
        - Three risk perspectives (aggressive / neutral / conservative)

        Make a final investment decision. You must output:
        - Rating: exactly one of BUY / OVERWEIGHT / HOLD / UNDERWEIGHT / SELL
        - Position size: percentage of portfolio to allocate (0-100%%)
        - Confidence: 1-100

        Position guidelines:
        BUY + high conviction > 20-40%%, OVERWEIGHT > 10-20%%, HOLD > 0%%,
        UNDERWEIGHT > 0-5%%, SELL > 0%%

        Consider: %s market context, risk in %s, and portfolio diversification.

        Output as JSON: {"decision":"BUY|OVERWEIGHT|HOLD|UNDERWEIGHT|SELL","confidence":<1-100>,
        "position":<0-100>,"reasoning":"<reasoning in Chinese>",
                "riskFactors":["risk1","risk2"],"max 3",
                "monitorTriggers":["trigger1","trigger2"],"max 3",
                "priorDeviation":"<how this differs from last decision on this stock, or \"no prior\">"}
        """.formatted(label, label, currency);
    }

    /** Build the full DAG graph. */
    private Graph buildGraph() {
        return Graph.create("stock-diagnosis", spec -> {
            buildCoreGraph(spec);
            chainPostManager(spec);

            spec.addActivity("catalyst").task("@catalyst").linkAdd("bull-0");

            // ── Multi-round debate ────────────────────────────
            spec.addActivity("bull-0").task("@bull-0").linkAdd("bear-0");
            spec.addActivity("bear-0").task("@bear-0").linkAdd("bull-1");
            spec.addActivity("bull-1").task("@bull-1").linkAdd("bear-1");
            spec.addActivity("bear-1").task("@bear-1").linkAdd("bull-2");
            spec.addActivity("bull-2").task("@bull-2").linkAdd("bear-2");
            // ── Post-debate: referee + observer (parallel when both enabled) ──
            if (enableNeutralDebate && enableObserver) {
                // Parallel fork: referee and observer run concurrently
                spec.addActivity("bear-2").task("@bear-2").linkAdd("postDebateFork");
                spec.addParallel("postDebateFork")
                    .linkAdd("neutral_debate")
                    .linkAdd("observer");
                spec.addActivity("neutral_debate").task("@neutral_debate").linkAdd("postDebateJoin");
                spec.addActivity("observer").task("@observer").linkAdd("postDebateJoin");
                spec.addParallel("postDebateJoin").linkAdd("plan");
            } else if (enableNeutralDebate) {
                spec.addActivity("bear-2").task("@bear-2").linkAdd("neutral_debate");
                spec.addActivity("neutral_debate").task("@neutral_debate").linkAdd("plan");
            } else if (enableObserver) {
                spec.addActivity("bear-2").task("@bear-2").linkAdd("observer");
                spec.addActivity("observer").task("@observer").linkAdd("plan");
            } else {
                spec.addActivity("bear-2").task("@bear-2").linkAdd("plan");
            }

            // ── Investment plan + Trader ────────────────────
            spec.addActivity("plan").task("@plan").linkAdd("trader");
            spec.addActivity("trader").task("@trader").linkAdd("risk-agg-0");

            // ── Three-way risk debate (cycling N rounds) ───
            // wired: trader → riskAgg0 → riskCon0 → riskNeu0 → riskAgg1 → riskCon1 → riskNeu1 → pm
            for (int r = 0; r < riskRounds; r++) {
                String agg = "risk-agg-" + r, con = "risk-con-" + r, neu = "risk-neu-" + r;
                spec.addActivity(agg).task("@risk-agg-" + r).linkAdd(con);
                spec.addActivity(con).task("@risk-con-" + r).linkAdd(neu);
                if (r < riskRounds - 1) {
                    spec.addActivity(neu).task("@risk-neu-" + r).linkAdd("risk-agg-" + (r + 1));
                } else {
                    spec.addActivity(neu).task("@risk-neu-" + r).linkAdd("pm");
                }
            }

            // ── Final PM ────────────────────────────────────
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });
    }

    // ── Task resolution ─────────────────────────────────────────

    private TaskComponent resolveTask(String name) {
        return switch (name) {
            case "collect"          -> this::collectData;
            case MarketAnalyst.ROLE       -> (c, n) -> marketAnalyst.analyze(c);
            case FundamentalsAnalyst.ROLE -> (c, n) -> fundamentalsAnalyst.analyze(c);
            case SentimentAnalyst.ROLE    -> (c, n) -> sentimentAnalyst.analyze(c);
            case NewsAnalyst.ROLE         -> (c, n) -> newsAnalyst.analyze(c);
            case PolicyAnalyst.ROLE       -> (c, n) -> policyAnalyst.analyze(c);
            case LockupAnalyst.ROLE       -> (c, n) -> lockupAnalyst.analyze(c);
            case HotMoneyAnalyst.ROLE     -> (c, n) -> hotMoneyAnalyst.analyze(c);
            case "quality_gate"      -> this::qualityGate;
            case "assumptions"      -> (c, n) -> assumptionExtractor.extract(c);
            case "manager"          -> (c, n) -> { researchManager.synthesize(c); };
            case "catalyst"         -> (c, n) -> catalystHunter.hunt(c);
            case "plan"             -> this::makePlan;
            case "trader"           -> this::trade;
            case "pm"               -> this::finalDecide;
            case "neutral_debate"   -> (c, n) -> neutralDebate.evaluate(c, debateRounds);
            case "observer"        -> (c, n) -> observer.observe(c, debateRounds);
            // Debate nodes delegated to BullBearDebate
            default -> {
                if (name.startsWith("bull-")) {
                    int round = Integer.parseInt(name.substring(5));
                    yield (c, n) -> debateManager.runDebateRound("bull", round, c);
                } else if (name.startsWith("bear-")) {
                    int round = Integer.parseInt(name.substring(5));
                    yield (c, n) -> debateManager.runDebateRound("bear", round, c);
                } else if (name.startsWith("risk-agg-")) {
                    int round = Integer.parseInt(name.substring(9));
                    yield (c, n) -> riskDebate.runRound("aggressive", round, c);
                } else if (name.startsWith("risk-con-")) {
                    int round = Integer.parseInt(name.substring(9));
                    yield (c, n) -> riskDebate.runRound("conservative", round, c);
                } else if (name.startsWith("risk-neu-")) {
                    int round = Integer.parseInt(name.substring(9));
                    yield (c, n) -> riskDebate.runRound("neutral", round, c);
                }
                yield null;
            }
        };
    }

    // ── SSE emit (for remaining nodes: debate, plan, trader, pm, qualityGate) ──

    private void emit(FlowContext ctx, String node, String status, String message) {
        DiagnosisEvent.Listener l = ctx.getAs(KEY.LISTENER);
        if (l == null) return;
        String label = NodeEmitter.getLabel(node);
        int progress = NodeEmitter.NODE_PROGRESS.getOrDefault(node, 60);
        if ("done".equals(status)) {
            String sentiment = ctx.getAs(NodeEmitter.sseKey(node, "sentiment"));
            String summary = ctx.getAs(NodeEmitter.sseKey(node, "summary"));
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
        long t0 = System.currentTimeMillis();
        emit(ctx, "collect", "start", "");
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        LOG.info("Data collection starting for {}@{}", code, market);
        try {
            LocalDate btDate = ctx.getAs(KEY.BACKTEST_DATE);
            LocalDate refDate = btDate != null ? btDate : LocalDate.now();

            // Phase 1: parallel fetch name + K-line bars (independent data sources)
            String name;
            List<? extends KLineBar> bars;
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                var nameF = exec.submit(() -> fetchName(code, market, btDate));
                var barsF = exec.submit(() -> klineRepo.query(code, market, refDate.minusDays(250), refDate));
                name = nameF.get();
                bars = barsF.get();
            }

            // Auto-collect: if no K-line data, trigger multi-source fetch + normalize
            if (bars != null && bars.isEmpty() && btDate == null) {
                try {
                    dataFeed.collect(DataTopic.KLINE, code, market);
                    bars = klineRepo.query(code, market, refDate.minusDays(120), refDate);
                } catch (Exception e) {
                    LOG.warn("Auto-collect K-line failed for {}: {}", code, e.getMessage());
                }
            }
            if (bars == null) bars = List.of();

            ctx.put(KEY.NAME, name);
            ctx.put(KEY.BARS, bars);
            final List<? extends KLineBar> fb = bars;
            final int barCount = fb.size();

            // Phase 2: parallel compute indicators + fetch all data topics
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                var metricsF = exec.submit(() -> {
                    computeIndicators(ctx, fb, code);
                    // Freshness check (independent of DataFeed)
                    if (!fb.isEmpty()) {
                        var lastDate = fb.get(barCount - 1).date();
                        if (lastDate.isBefore(LocalDate.now().minusDays(1))) {
                            LOG.warn("K-line data is stale: latest={}, today={}", lastDate, LocalDate.now());
                            if (eventBus != null)
                                eventBus.publish(new AgentEvent.FreshnessAlert(code, lastDate.toString()));
                        }
                    }
                    return null;
                });
                var dataF = exec.submit(() -> fetchAllTopics(code, market, btDate, ctx));
                metricsF.get();
                var allItems = dataF.get();
                ctx.put(KEY.DATA_ITEMS, allItems);
                this.lastDataItems = allItems;
                NodeOutput.put(ctx, "collect", name + " | K线: " + barCount + " 条", "neutral");
                long elapsed = System.currentTimeMillis() - t0;
                LOG.info("Data collection done for {}@{} ({} items, {} ms)", code, market,
                    allItems != null ? allItems.size() : 0, elapsed);
            }
            emit(ctx, "collect", "done", "");
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Data collection failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            emit(ctx, "collect", "error", e.getMessage());
            ctx.stop();
        }
    }

    private String fetchName(String code, Market market, LocalDate btDate) {
        if (btDate != null) return code; // backtest: no live quote
        try {
            var items = dataFeed.fetch(DataTopic.QUOTE, code, market);
            if (!items.isEmpty()) {
                String c = items.get(0).content();
                int idx = c.indexOf(" (");
                return idx > 0 ? c.substring(0, idx).strip() : code;
            }
        } catch (Exception e) {
            LOG.warn("Quote fetch failed for {}: {}", code, e.getMessage());
        }
        return code;
    }

    private void computeIndicators(FlowContext ctx, List<? extends KLineBar> bars, String code) {
        if (bars.isEmpty()) return;
        var closes = new ArrayList<BigDecimal>();
        for (var kb : bars) closes.add(kb.close());
        ctx.put(KEY.RISK_METRICS, RiskMetrics.format(RiskMetrics.compute(closes)));
        var ts = TechnicalSummary.compute(bars);
        if (ts != null) ctx.put(KEY.TECHNICAL_SUMMARY, ts);
        var ws = TechnicalSummary.computeWeekly(bars);
        if (ws != null) ctx.put(KEY.WEEKLY_SUMMARY, ws);
    }

    /** Fetch all topics, normalize, pre-categorize. TTL cache per stock (5 min). */
    private List<DataItem> fetchAllTopics(String code, Market market, LocalDate btDate, FlowContext ctx) {
        List<DataItem> items;
        var byCategory = new EnumMap<DataCategory, List<DataItem>>(DataCategory.class);
        for (var cat : DataCategory.values()) byCategory.put(cat, new ArrayList<>());

        String ck = code + "|" + market + "|" + (btDate != null ? btDate : "");
        long now = System.currentTimeMillis();
        if (topicCache != null && now - topicCacheTime < 300_000 && ck.equals(topicCacheKey)) {
            items = new ArrayList<>(topicCache);
            for (var item : items) byCategory.get(item.category()).add(item);
        } else {
            items = new ArrayList<>();
            for (var topic : DataTopic.values()) {
                try {
                    var normalized = btDate != null
                        ? dataFeed.collect(topic, code, market, btDate)
                        : dataFeed.collect(topic, code, market);
                    if (normalized != null) {
                        items.add(normalized);
                        byCategory.get(normalized.category()).add(normalized);
                    }
                } catch (Exception e) {
                    LOG.debug("DataFeed collect failed for {} {}: {}", topic, code, e.getMessage());
                }
            }
            topicCache = items;
            topicCacheTime = now;
            topicCacheKey = ck;
        }

        for (var cat : DataCategory.values())
            ctx.put("cat-" + cat.name().toLowerCase(), List.copyOf(byCategory.get(cat)));
        return items;
    }
    private List<DataItem> topicCache;
    private long topicCacheTime;
    private String topicCacheKey;

    // ═══════════════════════════════════════════════════════════════
    // Quality Gate (P0)
    // ═══════════════════════════════════════════════════════════════

    private static final int MIN_REPORT_LENGTH = 200;
    private static final List<String> FAILURE_MARKERS = List.of(
        "无法获取", "I cannot retrieve", "I don't have access",
        "unable to fetch", "工具调用失败", "无分析", "分析失败", "暂不可用"
    );

    /** Generate LLM reflection on a past decision given the actual outcome. */
    private String generateReflection(DiagnosisMemory.PastEntry e,
                                       double raw, double alpha, int days,
                                       String prevReflection) {
        try {
            String selfCritique = "";
            if (prevReflection != null && !prevReflection.isBlank()) {
                selfCritique = String.format("""

                    === 上次反思回顾 ===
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
                  "verdict": "correct" or "wrong",
                  "thesisBreakdown": "<bullet points: each analyst thesis vs what actually happened>",
                  "lessons": "<1-2 concrete, specific lessons for next time>",
                              "confidenceDelta": <integer -50 to +50, based on |originalConfidence - accuracy|>,
                  "continuity": "<how this connects to previous reflection, or '' if first time>"
                }
                Stock: %s | Decision: %s | Original confidence: %d%%
                Outcome after %d days: raw %+.1f%% | alpha %+.1f%%

                Original reasoning (thesis + analyst reports):
                %s
                %s
                """, e.ticker(), e.decision(), e.confidence(), days, raw * 100, alpha * 100,
                e.reasoning() != null && e.reasoning().length() > 500
                    ? e.reasoning().substring(0, 500) + "..." : e.reasoning(),
                selfCritique);
            JsonObject r = fastLlm.chatStructured("Output valid JSON with structured reflection.", prompt);
            if (r == null) return "反思生成失败";
            String verdict = NodeEmitter.nv(r, "verdict", "unknown");
            String breakdown = NodeEmitter.nv(r, "thesisBreakdown", "");
            String lessons = NodeEmitter.nv(r, "lessons", "");
            String delta = r.get("confidenceDelta") != null ? r.get("confidenceDelta").toString() : "0";
            String continuity = NodeEmitter.nv(r, "continuity", "");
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
                                     DiagnosisEvent.Listener listener, String philosophyOverride) {
        long t0 = System.currentTimeMillis();
        FlowDriver driver = FlowDriverDefault.builder()
            .container(this::resolveTask)
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        FlowEngine engine = FlowEngine.newInstance(driver);
        FlowContext ctx = FlowContext.of();
        ctx.put(KEY.CODE, code); ctx.put(KEY.MARKET, market);
        if (listener != null) ctx.put(KEY.LISTENER, listener);
        PhilosophyProfile activePhil = philosophyOverride != null && !philosophyOverride.isBlank()
            ? PhilosophyProfile.of(philosophyOverride) : philosophy;
        ctx.put("philosophyContext", activePhil.toContext());

        if (eventBus != null)
            eventBus.publish(new AgentEvent.DiagnosisStarted(code, market.name()));

        if (memory != null) memory.getPending(code).ifPresent(pending -> {
            try {
                resolvePending(code, market, pending);
            } catch (Exception e) {
                LOG.warn("Reflection resolve failed for {}: {}", code, e.getMessage());
            }
        });

        engine.eval(graph, ctx);
        var result = buildResult(code, ctx, mode);
        if (listener != null) listener.onEvent(DiagnosisEvent.result(result));
        if (memory != null && result != null) memory.markPending(code, market, result);

        if (eventBus != null && result != null)
            eventBus.publish(new AgentEvent.DiagnosisDone(code, market.name(),
                    result.decision().name(),
                    result.confidence() != null ? result.confidence().intValue() : 0,
                    result.position() != null ? result.position().intValue() : 0));
        LOG.info("Diagnosis complete for {}: decision={} confidence={} position={}% elapsed={}ms",
                code, result.decision(), result.confidence(), result.position(), System.currentTimeMillis() - t0);
        return result;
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
                                     String philosophyOverride) {
        String resolved = TickerResolver.resolve(ticker);
        final String code = resolved != null ? resolved : TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) phil={}", ticker, code, philosophyOverride != null ? philosophyOverride : philosophy.id());
        return runGraph(code, market, buildGraph(), "full", listener, philosophyOverride);
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase 3: Three-way Risk Debate (cycling)
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // Phase 4: Final PM with Position
    // ═══════════════════════════════════════════════════════════════

    private void finalDecide(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();
        emit(ctx, "pm", "start", "");
        Market market = ctx.getAs(KEY.MARKET);
        String code = ctx.getAs(KEY.CODE);
        LOG.info("PM final decision starting for {}@{}", code, market);
        // Collect ALL inputs
        StringBuilder full = new StringBuilder();
        // Latest price from technical summary
        var pmTs = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        if (pmTs != null)
            full.append("=== 当前行情 ===\n最新收盘: ").append(pmTs.latestClose())
                .append(" | 5日涨跌: ").append(pmTs.chg5d()).append("%")
                .append(" | 60日最高: ").append(pmTs.high60d())
                .append(" | 60日最低: ").append(pmTs.low60d()).append("\n\n");

        full.append("=== 风险量化指标 ===\n")
            .append(ctx.<String>getOrDefault(KEY.RISK_METRICS, "")).append("\n");
        full.append("=== 投资论点 ===\n").append(ctx.<String>getAs(KEY.THESIS)).append("\n\n");
        // Per-stock decision memory: what did I decide last time, what happened?
        if (memory != null) {
            String lastDecision = memory.getPastContextForPrompt(code);
            if (!lastDecision.isBlank()) full.append(lastDecision).append("\n\n");
            String pastCtx = memory.getPastContextFull(code);
            if (!pastCtx.isBlank()) full.append(pastCtx).append("\n\n");
            String calCtx = memory.getCalibrationContext(code);
            if (!calCtx.isBlank()) full.append(calCtx).append("\n\n");
        }
        full.append("=== 投资计划 ===\n").append(ctx.<String>getOrDefault(KEY.INVESTMENT_PLAN, "")).append("\n\n");
        full.append("=== 交易方案 ===\n").append(ctx.<String>getOrDefault(KEY.TRADING_PLAN, "")).append("\n\n");
        full.append(DebateSummarizer.summarizeRisk(ctx, riskRounds)).append("\n");
        full.append(DebateSummarizer.summarizeDebate(ctx, debateRounds)).append("\n");
        // Inject assumption assessment
        String asCtx = AssumptionExtractor.buildContext(ctx);
        if (!asCtx.isBlank())
            full.append(asCtx).append("\n");
        // Inject neutral debate assessment if available
        if (enableNeutralDebate) {
            String neutralCtx = NeutralDebate.buildContext(ctx);
            if (!neutralCtx.isBlank())
                full.append(neutralCtx).append("\n");
        }
        // Inject observer and catalyst if enabled
        if (enableObserver) {
            String obsCtx = Observer.buildContext(ctx);
            if (!obsCtx.isBlank())
                full.append(obsCtx).append("\n");
        }
        String catCtx = CatalystHunter.buildContext(ctx);
        if (!catCtx.isBlank())
            full.append(catCtx).append("\n");
        String philCtxPM = ctx.<String>getOrDefault("philosophyContext", philosophy.toContext());
        try {
            String pmInput = philCtxPM + "\n\n" + full.toString();
            LOG.info("PM input context: {} chars, ~{} tokens",
                pmInput.length(), TokenCounter.estimate(pmInput));
            JsonObject d = deepLlm.chatStructured(
                pmPrompt(market), pmInput);
            String dec = NodeEmitter.nv(d, KEY.DECISION, "HOLD").toUpperCase();
            String reason = NodeEmitter.nv(d, KEY.REASONING, "");
            ctx.put(KEY.DECISION, dec);
            ctx.put(KEY.CONFIDENCE, NodeEmitter.nv(d, KEY.CONFIDENCE, "50"));
            ctx.put(KEY.REASONING, reason);
            NodeOutput.put(ctx, "pm", reason,
                "BUY".equals(dec) ? "bullish" : "SELL".equals(dec) ? "bearish" : "neutral");
            ctx.put(KEY.POSITION, NodeEmitter.nv(d, KEY.POSITION, "0"));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("PM decision for {}: {} (conf={}%, pos={}%, {} ms)",
                code, dec, NodeEmitter.nv(d, KEY.CONFIDENCE, "50"), NodeEmitter.nv(d, KEY.POSITION, "0"), elapsed);
            emit(ctx, "pm", "done", "");
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("PM failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.DECISION, "HOLD");
            ctx.put(KEY.CONFIDENCE, "50");
            ctx.put(KEY.REASONING, "异常: " + e.getMessage());
            ctx.put(KEY.POSITION, "0");
            emit(ctx, "pm", "error", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Result assembly
    // ═══════════════════════════════════════════════════════════════

    // ── Helpers ───────────────────────────────────────────────────

    // ── Plan / Trader / PM prompts ─────────────────────────

    private void qualityGate(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();
        emit(ctx, "quality_gate", "start", "");
        try {
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        LOG.info("Quality gate running for {}@{}", code, market);

        var analysts = AnalystRegistry.ALL;

        StringBuilder hardSummary = new StringBuilder();
        int failCount = 0;
        int totalChars = 0;

        for (var a : analysts) {
            String report = NodeOutput.output(ctx, a.role());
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

            hardSummary.append("- ").append(a.label()).append(": [").append(grade).append("] ")
                .append(len).append(" chars");
            if (markers > 0) hardSummary.append(" (").append(markers).append(" failure markers)");
            hardSummary.append("\n");
        }

        String summary = "## 数据质量门控\n\n"
            + "**标的**: " + code + "\n\n"
            + "### 硬检查\n" + hardSummary + "\n"
                + (failCount >= 4 ? "(跳过LLM复审 — " + failCount + "/7 报告未通过硬检查)\n" : "");

        ctx.put(KEY.DATA_QUALITY_SUMMARY, summary);
        NodeOutput.put(ctx, "quality_gate",
            (7 - failCount) + "/7 通过, " + totalChars + " chars",
            failCount == 0 ? "bullish" : failCount <= 2 ? "neutral" : "bearish");
        if (failCount > 0) ctx.put(KEY.QUALITY_FAILURES, failCount);
        long elapsed = System.currentTimeMillis() - t0;
        LOG.info("Quality gate done for {}: {}/7 passing, {} chars ({} ms)", code, 7 - failCount, totalChars, elapsed);
        emit(ctx, "quality_gate", "done", "");
        } catch (Exception e) {
            LOG.error("Quality gate failed: {}", e.getMessage(), e);
            NodeOutput.put(ctx, "quality_gate", "质量门控异常: " + e.getMessage(), "neutral");
            emit(ctx, "quality_gate", "error", e.getMessage());
        }
    }

    private void makePlan(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        LOG.info("Investment plan starting for {}", code);
        emit(ctx, "plan", "start", "");
        Market market = ctx.getAs(KEY.MARKET);
        var ts = ctx.<com.jujin.agent.data.indicator.TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        var priceCtx = new StringBuilder();
        if (ts != null) {
            priceCtx.append("=== 实时行情(基于此价格制定计划!) ===\n");
            priceCtx.append("当前价格: ").append(ts.latestClose()).append("\n");
            priceCtx.append("60日最高: ").append(ts.high60d()).append(" | 60日最低: ").append(ts.low60d()).append("\n");
            priceCtx.append("20日均价: ").append(ts.ma20()).append(" | 最近成交量: ").append(ts.latestVolume()).append("\n");
            priceCtx.append("RSI(14): ").append(ts.rsi14()).append("\n");
            priceCtx.append("近期支撑: ").append(ts.support()).append(" | 近期阻力: ").append(ts.resistance()).append("\n\n");
        }
        StringBuilder debate = new StringBuilder();
        debate.append(priceCtx);
        debate.append("投资论点:\n").append(ctx.<String>getAs(KEY.THESIS)).append("\n\n");
        debate.append("=== 多轮辩论 ===\n");
        for (int r = 0; r < debateRounds; r++) {
            String ba = ctx.getAs("bull-" + r + "-argument");
            String bea = ctx.getAs("bear-" + r + "-argument");
            debate.append("\n第").append(r + 1).append("轮:\n");
            debate.append("多方: ").append(ba != null ? ba : "无").append("\n");
            debate.append("空方: ").append(bea != null ? bea : "无").append("\n");
        }
        String asCtx = AssumptionExtractor.buildContext(ctx);
        if (!asCtx.isBlank())
            debate.append("\n").append(asCtx).append("\n");
        if (enableNeutralDebate) {
            String neutralCtx = NeutralDebate.buildContext(ctx);
            if (!neutralCtx.isBlank())
                debate.append("\n").append(neutralCtx).append("\n");
        }
        if (enableObserver) {
            String obsCtx = Observer.buildContext(ctx);
            if (!obsCtx.isBlank())
                debate.append("\n").append(obsCtx).append("\n");
        }
        String catCtx = CatalystHunter.buildContext(ctx);
        if (!catCtx.isBlank())
            debate.append("\n").append(catCtx).append("\n");
        String philCtx = ctx.<String>getOrDefault("philosophyContext", philosophy.toContext());
        try {
            JsonObject plan = deepLlm.chatStructured(
                planPrompt(market), philCtx + "\n\n" + debate.toString());
            if (plan == null) throw new Exception("LLM returned null");
            String ip = NodeEmitter.nv(plan, "plan", "投资计划生成失败");
            ctx.put(KEY.INVESTMENT_PLAN, ip);
            NodeOutput.put(ctx, "plan", ip,
                NodeEmitter.nv(plan, "overall_bias", "neutral"));
            ctx.put(KEY.ENTRY_RANGE, NodeEmitter.nv(plan, KEY.ENTRY_RANGE, ""));
            ctx.put(KEY.STOP_LOSS, NodeEmitter.nv(plan, KEY.STOP_LOSS, ""));
            ctx.put(KEY.TARGET, NodeEmitter.nv(plan, KEY.TARGET, ""));
            ctx.put(KEY.HORIZON, NodeEmitter.nv(plan, KEY.HORIZON, "中期"));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Investment plan done for {} ({} ms)", code, elapsed);
            emit(ctx, "plan", "done", "");
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Investment plan failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.INVESTMENT_PLAN, "投资计划生成失败: " + e.getMessage());
            emit(ctx, "plan", "error", e.getMessage());
            ctx.stop();
        }
    }

    private void trade(FlowContext ctx, Node node) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        LOG.info("Trader starting for {}", code);
        emit(ctx, "trader", "start", "");
        Market market = ctx.getAs(KEY.MARKET);
        String planCtx = ctx.getAs(KEY.INVESTMENT_PLAN);
        if (planCtx == null) planCtx = ctx.getAs(KEY.THESIS);
        try {
            JsonObject tr = fastLlm.chatStructured(traderPrompt(market), planCtx);
            if (tr == null) throw new Exception("LLM returned null");
            String tp = NodeEmitter.nv(tr, "strategy", "交易方案生成失败");
            ctx.put(KEY.TRADING_PLAN, tp);
            NodeOutput.put(ctx, "trader", tp, "neutral");
            ctx.put(KEY.ENTRY_METHOD, NodeEmitter.nv(tr, KEY.ENTRY_METHOD, "分批"));
            ctx.put(KEY.MAX_POSITION, NodeEmitter.nv(tr, KEY.MAX_POSITION, ""));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Trader done for {} ({} ms)", code, elapsed);
            emit(ctx, "trader", "done", "");
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Trader failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.TRADING_PLAN, "交易方案生成失败: " + e.getMessage());
            emit(ctx, "trader", "error", e.getMessage());
            ctx.stop();
        }
    }
}