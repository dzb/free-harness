package com.jujin.agent.analysis;

/**
 * FlowContext key constants — the DAG's data contract.
 *
 * <p>Static keys use lowercase_underscore. Dynamic keys for debate/risk
 * rounds use hyphens to match their node-id prefix convention.
 * <p>PM-prefixed keys belong to the final Portfolio Manager decision step.
 */
public final class KEY {

    private KEY() {}

    // ── Input / setup ───────────────────────────────────
    public static final String CODE          = "code";
    public static final String MARKET        = "market";
    public static final String MODE          = "mode";
    public static final String LISTENER      = "listener";
    public static final String BACKTEST_DATE = "backtest_date";
    public static final String NAME          = "name";

    // ── Raw data ────────────────────────────────────────
    public static final String BARS                 = "bars";
    public static final String VOLATILITY_METRICS   = "volatility_metrics";
    public static final String TECHNICAL_SUMMARY    = "technical_summary";
    public static final String WEEKLY_SUMMARY       = "weekly_summary";

    // ── Quality gate ────────────────────────────────────
    public static final String DATA_QUALITY_SUMMARY   = "data_quality_summary";
    public static final String QUALITY_FAILURE_COUNT   = "quality_failure_count";

    // ── Thesis ──────────────────────────────────────────
    public static final String THESIS              = "thesis";

    // ── Investment plan ─────────────────────────────────
    public static final String INVESTMENT_PLAN = "investment_plan";

    // ── Trading plan ────────────────────────────────────
    public static final String TRADING_PLAN  = "trading_plan";

    // ── Final PM decision ───────────────────────────────
    public static final String PM_DECISION    = "pm_decision";
    public static final String PM_CONFIDENCE  = "pm_confidence";
    public static final String PM_REASONING   = "pm_reasoning";
    public static final String ALLOCATION_PCT = "allocation_pct";

    // ── Assumption extraction ───────────────────────────
    public static final String ASSUMPTIONS        = "assumptions";
    public static final String ASSUMPTION_RISKS   = "assumption_risks";

    // ── Neutral debate referee ──────────────────────────
    public static final String NEUTRAL_DEBATE_NET_TILT      = "neutral_debate_net_tilt";
    public static final String NEUTRAL_DEBATE_STRONGER_SIDE  = "neutral_debate_stronger_side";
    public static final String NEUTRAL_DEBATE_AGREEMENT      = "neutral_debate_agreement";
    public static final String NEUTRAL_DEBATE_DISAGREEMENT   = "neutral_debate_disagreement";
    public static final String NEUTRAL_DEBATE_BULL_STRONGEST = "neutral_debate_bull_strongest";
    public static final String NEUTRAL_DEBATE_BEAR_STRONGEST = "neutral_debate_bear_strongest";
    public static final String NEUTRAL_DEBATE_BLIND_SPOTS    = "neutral_debate_blind_spots";
    public static final String NEUTRAL_DEBATE_ADVICE         = "neutral_debate_advice";
    public static final String NEUTRAL_DEBATE_CONFIDENCE     = "neutral_debate_confidence";

    // ── Dynamic key helpers (hyphen convention matching node-ids) ──

    public static String debate_summary(String side, int round)   { return side + "-" + round + "-summary"; }
    public static String debate_conviction(String side, int round) { return side + "-" + round + "-conviction"; }
    public static String risk_position(String stance, int round)  { return "risk-" + stance + "-" + round + "-position"; }
}
