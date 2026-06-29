package com.jujin.agent.analysis;

/**
 * Centralized FlowContext key constants — unified lowercase_underscore format.
 *
 * <p>Prefixes identify key category: role_, cat_, risk_, debate_, neutral_debate_
 */
public final class KEY {

    private KEY() {}

    // ── Input / setup ───────────────────────────────────
    public static final String CODE          = "code";
    public static final String MARKET        = "market";
    public static final String LISTENER      = "listener";
    public static final String BACKTEST_DATE = "backtest_date";
    public static final String NAME          = "name";

    // ── Raw data ────────────────────────────────────────
    public static final String BARS              = "bars";
    public static final String DATA_ITEMS        = "data_items";
    public static final String RISK_METRICS      = "risk_metrics";
    public static final String TECHNICAL_SUMMARY = "technical_summary";
    public static final String WEEKLY_SUMMARY    = "weekly_summary";
    public static final String COLLECT_SUMMARY   = "collect_summary";
    public static final String COLLECT_SENTIMENT = "collect_sentiment";

    // ── Quality gate ────────────────────────────────────
    public static final String DATA_QUALITY_SUMMARY  = "data_quality_summary";
    public static final String QUALITY_GATE_SENTIMENT = "quality_gate_sentiment";
    public static final String QUALITY_GATE_SUMMARY   = "quality_gate_summary";
    public static final String QUALITY_FAILURES       = "quality_failures";

    // ── Thesis / Manager ────────────────────────────────
    public static final String THESIS            = "thesis";
    public static final String MANAGER_SENTIMENT = "manager_sentiment";
    public static final String MANAGER_SUMMARY   = "manager_summary";

    // ── Investment plan ─────────────────────────────────
    public static final String INVESTMENT_PLAN = "investment_plan";
    public static final String PLAN_SUMMARY    = "plan_summary";
    public static final String PLAN_SENTIMENT  = "plan_sentiment";
    public static final String ENTRY_RANGE     = "entry_range";
    public static final String STOP_LOSS       = "stop_loss";
    public static final String TARGET          = "target";
    public static final String HORIZON         = "horizon";

    // ── Trading plan ────────────────────────────────────
    public static final String TRADING_PLAN     = "trading_plan";
    public static final String TRADER_SENTIMENT = "trader_sentiment";
    public static final String TRADER_SUMMARY   = "trader_summary";
    public static final String ENTRY_METHOD     = "entry_method";
    public static final String MAX_POSITION     = "max_position";

    // ── Final PM ────────────────────────────────────────
    public static final String DECISION     = "decision";
    public static final String CONFIDENCE   = "confidence";
    public static final String REASONING    = "reasoning";
    public static final String PM_SENTIMENT = "pm_sentiment";
    public static final String PM_SUMMARY   = "pm_summary";
    public static final String POSITION     = "position";

    // ── Assumption extraction ───────────────────────────
    public static final String ASSUMPTIONS          = "assumptions";
    public static final String ASSUMPTION_RISKS     = "assumption_risks";
    public static final String ASSUMPTION_QUALITY   = "assumption_quality";
    public static final String ASSUMPTION_SUMMARY   = "assumption_summary";
    public static final String ASSUMPTIONS_SUMMARY  = "assumptions_summary";
    public static final String ASSUMPTIONS_SENTIMENT = "assumptions_sentiment";

    // ── Catalyst hunter ─────────────────────────────────
    public static final String CATALYST_SUMMARY   = "catalyst_summary";
    public static final String CATALYST_SENTIMENT = "catalyst_sentiment";

    // ── Observer ────────────────────────────────────────
    public static final String OBSERVER_SUMMARY   = "observer_summary";
    public static final String OBSERVER_SENTIMENT = "observer_sentiment";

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
    public static final String NEUTRAL_DEBATE_SUMMARY        = "neutral_debate_summary";
    public static final String NEUTRAL_DEBATE_SENTIMENT      = "neutral_debate_sentiment";

    // ── Role names (with role_ prefix) ──────────────────
    public static final String ROLE_MARKET       = "role_market";
    public static final String ROLE_FUNDAMENTALS = "role_fundamentals";
    public static final String ROLE_SENTIMENT    = "role_sentiment";
    public static final String ROLE_NEWS         = "role_news";
    public static final String ROLE_POLICY       = "role_policy";
    public static final String ROLE_LOCKUP       = "role_lockup";
    public static final String ROLE_HOT_MONEY    = "role_hot_money";

    // ── Dynamic key helpers ─────────────────────────────

    public static String debate_argument(String side, int round)  { return side + "-" + round + "-argument"; }
    public static String debate_sentiment(String side, int round) { return side + "-" + round + "-sentiment"; }
    public static String debate_summary(String side, int round)   { return side + "-" + round + "-summary"; }
    public static String debate_conviction(String side, int round) { return side + "-" + round + "-conviction"; }
    public static String risk_argument(String stance, int round)  { return "risk-" + stance + "-" + round + "-argument"; }
    public static String risk_position(String stance, int round)  { return "risk-" + stance + "-" + round + "-position"; }
    public static String risk_node_sentiment(String stance, int round) {
        String a = switch (stance) { case "aggressive" -> "agg"; case "conservative" -> "con"; default -> "neu"; };
        return "risk-" + a + "-" + round + "-sentiment";
    }
    public static String risk_node_summary(String stance, int round) {
        String a = switch (stance) { case "aggressive" -> "agg"; case "conservative" -> "con"; default -> "neu"; };
        return "risk-" + a + "-" + round + "-summary";
    }
    public static String data_category(String category) { return "cat-" + category.toLowerCase(); }
}
