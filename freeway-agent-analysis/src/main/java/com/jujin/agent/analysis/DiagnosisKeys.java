package com.jujin.agent.analysis;

/**
 * Centralized FlowContext key constants for the diagnosis DAG.
 *
 * <p>Every ctx.put() / ctx.getAs() / ctx.getOrDefault() key used across
 * AnalyseGraph, the analyst classes, debate classes, and manager class
 * is defined here. Dynamic keys (per-role, per-round) use factory methods.
 */
public final class DiagnosisKeys {

    private DiagnosisKeys() {}

    // ── Input / setup ───────────────────────────────────
    public static final String CODE         = "code";
    public static final String MARKET       = "market";
    public static final String LISTENER     = "_listener";
    public static final String BACKTEST_DATE = "backtestDate";
    public static final String NAME         = "name";

    // ── Raw data ────────────────────────────────────────
    public static final String BARS            = "bars";
    public static final String DATA_ITEMS      = "dataItems";

    /** Pre-categorized data items key prefix, e.g. cat_NEWS, cat_FUNDAMENTALS. */
    public static String categorizedData(String category) { return "cat_" + category; }
    public static final String RISK_METRICS    = "riskMetrics";
    public static final String TECHNICAL_SUMMARY = "technicalSummary";
    public static final String WEEKLY_SUMMARY  = "weeklySummary";
    public static final String COLLECT_SUMMARY = "collectSummary";

    // ── Quality gate ────────────────────────────────────
    public static final String DATA_QUALITY_SUMMARY = "dataQualitySummary";
    public static final String QUALITY_GATE_SENTIMENT = "qualityGateSentiment";
    public static final String QUALITY_GATE_SUMMARY  = "qualityGateSummary";
    public static final String QUALITY_FAILURES       = "qualityFailures";

    // ── Thesis / Manager ────────────────────────────────
    public static final String THESIS            = "thesis";
    public static final String MANAGER_SENTIMENT = "managerSentiment";
    public static final String MANAGER_SUMMARY   = "managerSummary";

    // ── Investment plan ─────────────────────────────────
    public static final String INVESTMENT_PLAN = "investmentPlan";
    public static final String PLAN_SUMMARY    = "planSummary";
    public static final String PLAN_SENTIMENT  = "planSentiment";
    public static final String ENTRY_RANGE     = "entryRange";
    public static final String STOP_LOSS       = "stopLoss";
    public static final String TARGET          = "target";
    public static final String HORIZON         = "horizon";

    // ── Trading plan ────────────────────────────────────
    public static final String TRADING_PLAN    = "tradingPlan";
    public static final String TRADER_SENTIMENT = "traderSentiment";
    public static final String TRADER_SUMMARY  = "traderSummary";
    public static final String ENTRY_METHOD    = "entryMethod";
    public static final String MAX_POSITION    = "maxPosition";

    // ── Final PM ────────────────────────────────────────
    public static final String DECISION    = "decision";
    public static final String CONFIDENCE  = "confidence";
    public static final String REASONING   = "reasoning";
    public static final String PM_SENTIMENT = "pmSentiment";
    public static final String PM_SUMMARY  = "pmSummary";
    public static final String POSITION    = "position";

    // ── Factory: analyst output keys ────────────────────

    /** Analyst summary key, e.g. marketSummary, newsSummary. */
    public static String analystSummary(String role) { return role + "Summary"; }

    /** Analyst sentiment key, e.g. marketSentiment. */
    public static String analystSentiment(String role) { return role + "Sentiment"; }

    // ── Factory: debate keys ────────────────────────────

    /** Debate argument key, e.g. bull0Argument, bear2Argument. */
    public static String debateArgument(String side, int round) { return side + round + "Argument"; }

    /** Debate sentiment key, e.g. bull0Sentiment. */
    public static String debateSentiment(String side, int round) { return side + round + "Sentiment"; }

    /** Debate summary key, e.g. bear1Summary. */
    public static String debateSummary(String side, int round) { return side + round + "Summary"; }

    /** Debate conviction key, e.g. bull0Conviction. */
    public static String debateConviction(String side, int round) { return side + round + "Conviction"; }

    // ── Factory: risk debate keys ───────────────────────

    /** Risk debate argument key, e.g. riskAggressive0Argument. */
    public static String riskArgument(String stance, int round) {
        return "risk" + Character.toUpperCase(stance.charAt(0)) + stance.substring(1) + round + "Argument";
    }

    /** Risk debate position key, e.g. riskConservative1Position. */
    public static String riskPosition(String stance, int round) {
        return "risk" + Character.toUpperCase(stance.charAt(0)) + stance.substring(1) + round + "Position";
    }

    /** Risk debate DAG-node sentiment key, e.g. riskAgg0Sentiment. */
    public static String riskNodeSentiment(String stance, int round) {
        String prefix = switch (stance) {
            case "aggressive" -> "riskAgg";
            case "conservative" -> "riskCon";
            default -> "riskNeu";
        };
        return prefix + round + "Sentiment";
    }

    /** Risk debate DAG-node summary key, e.g. riskCon1Summary. */
    public static String riskNodeSummary(String stance, int round) {
        String prefix = switch (stance) {
            case "aggressive" -> "riskAgg";
            case "conservative" -> "riskCon";
            default -> "riskNeu";
        };
        return prefix + round + "Summary";
    }

    // ── Neutral debate referee ──────────────────────────

    public static final String NEUTRAL_DEBATE_NET_TILT      = "neutralDebateNetTilt";
    public static final String NEUTRAL_DEBATE_STRONGER_SIDE  = "neutralDebateStrongerSide";
    public static final String NEUTRAL_DEBATE_AGREEMENT      = "neutralDebateAgreement";
    public static final String NEUTRAL_DEBATE_DISAGREEMENT   = "neutralDebateDisagreement";
    public static final String NEUTRAL_DEBATE_BULL_STRONGEST = "neutralDebateBullStrongest";
    public static final String NEUTRAL_DEBATE_BEAR_STRONGEST = "neutralDebateBearStrongest";
    public static final String NEUTRAL_DEBATE_BLIND_SPOTS    = "neutralDebateBlindSpots";
    public static final String NEUTRAL_DEBATE_ADVICE         = "neutralDebateAdvice";
    public static final String NEUTRAL_DEBATE_CONFIDENCE     = "neutralDebateConfidence";
    public static final String NEUTRAL_DEBATE_SUMMARY        = "neutralDebateSummary";

    // ── Assumption extraction ─────────────────────────────
    public static final String ASSUMPTIONS         = "assumptions";
    public static final String ASSUMPTION_RISKS    = "assumptionRisks";
    public static final String ASSUMPTION_QUALITY  = "assumptionQuality";
    public static final String ASSUMPTION_SUMMARY  = "assumptionSummary";

    // ── Per-role names (used for summary/sentiment keys) ─

    public static final String ROLE_MARKET        = "market";
    public static final String ROLE_FUNDAMENTALS  = "fundamentals";
    public static final String ROLE_SENTIMENT     = "sentiment";
    public static final String ROLE_NEWS          = "news";
    public static final String ROLE_POLICY        = "policy";
    public static final String ROLE_LOCKUP        = "lockup";
    public static final String ROLE_HOT_MONEY     = "hotMoney";
}
