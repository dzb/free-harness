package com.jujin.harness.diagnosis.dag;

import com.jujin.harness.diagnosis.AnalystRegistry;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Graph;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Canonical key contract of the diagnosis pipeline — the single source of truth
 * for "which FlowContext keys must exist by the time the DAG reaches node X".
 *
 * <p>Keys are derived from what each node actually writes, split by mode. The
 * {@link CompletenessGate} measures a run against its own mode's expectations;
 * comparing a light run against full-mode keys would report a false shortfall.
 *
 * <p>{@link #DEBATE_ROUNDS_MAX} / {@link #RISK_ROUNDS} mirror the round nodes baked
 * into {@code graphs/stock-diagnosis.json}. {@link #validate(Graph)} fails fast
 * when the graph and these constants drift apart, since the graph is static
 * (not driven by config) — a mismatch would otherwise surface only at first
 * evaluation, as an unresolvable {@code @name}.
 */
public final class PipelineContract {

    /**
     * Maximum bull/bear debate rounds defined in the graph (bull_0..bull_N-1).
     * The effective count per run is configurable ({@code DIAGNOSIS_DEBATE_ROUNDS},
     * 0..4, default {@link #DEFAULT_DEBATE_ROUNDS} = 0/off); the DAG gates each
     * round on {@code debate_rounds} link conditions, so every round up to this
     * maximum must exist in the graph for any configured count to be routable.
     * At 0 the neutral referee is skipped too (no debate to adjudicate);
     * the observer runs in every mode and round count.
     */
    public static final int DEBATE_ROUNDS_MAX = 4;

    /** Debate rounds used when unconfigured — 0 = bull/bear debate off by default
     *  (referee rides along: no debate, nothing to referee). Config can raise to 1..4. */
    public static final int DEFAULT_DEBATE_ROUNDS = 0;

    /** FlowContext key carrying the effective debate round count for a run. */
    public static final String DEBATE_ROUNDS_KEY = "debate_rounds";
    /** Three-way risk rounds in the graph (risk_*_0..risk_*_N-1). */
    public static final int RISK_ROUNDS = 2;

    public static final String MODE_LIGHT = "light";
    public static final String MODE_FULL = "full";

    private PipelineContract() {}

    /**
     * Keys expected in FlowContext before {@code pm} runs, for the given mode.
     * Excludes PM's own outputs (the gate runs strictly pre-PM) and the
     * completeness node's own output.
     */
    public static Set<String> prePmKeys(String mode) {
        return prePmKeys(mode, DEFAULT_DEBATE_ROUNDS);
    }

    /**
     * FlowContext keys a given DAG node writes — production-side single source
     * (审计 1.4：旧契约的第四份副本手写在 DiagnosisPipelineContractTest)。
     * 契约测试据此验证 prePmKeys 的每个键都归属于某个可达节点。
     */
    public static java.util.Set<String> nodeProduces(String node) {
        var keys = new java.util.HashSet<String>();
        switch (node) {
            case "collect" -> keys.addAll(java.util.List.of(KEY.CODE, KEY.MARKET, KEY.NAME,
                KEY.VOLATILITY_METRICS, KEY.summary("collect"), KEY.sentiment("collect")));
            case "quality_gate" -> keys.addAll(java.util.List.of(KEY.QUALITY_SUMMARY,
                KEY.QUALITY_FAILURE_COUNT, KEY.summary("quality_gate"), KEY.sentiment("quality_gate")));
            case "manager" -> keys.addAll(java.util.List.of(KEY.THESIS,
                KEY.summary("manager"), KEY.sentiment("manager")));
            case "assumptions" -> keys.addAll(java.util.List.of(KEY.summary("assumptions"),
                KEY.sentiment("assumptions")));
            case "plan" -> keys.addAll(java.util.List.of(KEY.INVESTMENT_PLAN, KEY.LLM_PLAN_ENTRY_RANGE,
                KEY.LLM_PLAN_STOP_LOSS, KEY.LLM_PLAN_TARGET, KEY.LLM_PLAN_HORIZON,
                KEY.LLM_PLAN_RISK_REWARD, KEY.summary("plan"), KEY.sentiment("plan")));
            case "trader" -> keys.addAll(java.util.List.of(KEY.TRADER_PLAN,
                KEY.summary("trader"), KEY.sentiment("trader")));
            case "neutral_debate" -> keys.addAll(java.util.List.of(KEY.NEUTRAL_NET_TILT,
                KEY.NEUTRAL_STRONGER_SIDE, KEY.NEUTRAL_AGREEMENT, KEY.NEUTRAL_DISAGREEMENT,
                KEY.NEUTRAL_BULL_STRONGEST, KEY.NEUTRAL_BEAR_STRONGEST, KEY.NEUTRAL_BLIND_SPOTS,
                KEY.NEUTRAL_ADVICE, KEY.NEUTRAL_CONFIDENCE,
                KEY.summary("neutral_debate"), KEY.sentiment("neutral_debate")));
            case "observer" -> keys.addAll(java.util.List.of(KEY.OBSERVER_INSIGHT, KEY.OBSERVER_INVERSION,
                KEY.OBSERVER_FLAWS, KEY.OBSERVER_PRINCIPLES, KEY.OBSERVER_QUALITY, KEY.OBSERVER_ADVICE,
                KEY.summary("observer"), KEY.sentiment("observer")));
            case "catalyst" -> keys.addAll(java.util.List.of(KEY.CATALYST_EVENTS,
                KEY.CATALYST_NEAR_TERM_WATCH, KEY.summary("catalyst"), KEY.sentiment("catalyst")));
            case "pm" -> keys.addAll(java.util.List.of(KEY.PM_DECISION, KEY.PM_CONFIDENCE,
                KEY.PM_REASONING, KEY.PM_POSITION, KEY.PM_KEY_FACTOR, KEY.PM_DISSENT_RULING,
                KEY.PM_INVALIDATION, KEY.PM_CONFIDENCE_BASIS,
                KEY.summary("pm"), KEY.sentiment("pm")));
            case "completeness" -> keys.addAll(java.util.List.of(
                KEY.summary("completeness"), KEY.sentiment("completeness")));
            default -> {
                for (var a : com.jujin.harness.diagnosis.AnalystRegistry.ALL) {
                    if (a.role().equals(node)) keys.addAll(java.util.List.of(
                        KEY.summary(node), KEY.sentiment(node), KEY.confidence(node)));
                }
                for (int r = 0; r < DEBATE_ROUNDS_MAX; r++) {
                    for (String side : java.util.List.of("bull", "bear")) {
                        if (node.equals(side + "_" + r)) {
                            keys.addAll(java.util.List.of(KEY.debate_argument(side, r),
                                KEY.debate_conviction(side, r), KEY.debate_confidence(side, r),
                                KEY.summary(node), KEY.sentiment(node)));
                        }
                    }
                }
                for (int r = 0; r < RISK_ROUNDS; r++) {
                    if (node.equals(riskRoundNodeId(r))) {
                        keys.add(KEY.summary(node));
                        keys.add(KEY.sentiment(node));
                        for (String stance : java.util.List.of("aggressive", "conservative", "neutral")) {
                            keys.addAll(java.util.List.of(KEY.risk_argument(stance, r),
                                KEY.risk_position(stance, r), KEY.risk_stop(stance, r),
                                KEY.risk_confidence(stance, r)));
                        }
                    }
                }
            }
        }
        return keys;
    }

    /**
     * Keys expected before {@code pm} for a mode and an EFFECTIVE round count. The
     * count matters: a run configured for 2 rounds legitimately produces no keys for
     * rounds 3-4, so demanding them would report a false shortfall.
     */
    public static Set<String> prePmKeys(String mode, int debateRounds) {
        boolean full = MODE_FULL.equals(mode);
        var keys = new LinkedHashSet<String>();

        // ── Setup + collect ──
        keys.add(KEY.CODE);
        keys.add(KEY.MARKET);
        keys.add(KEY.NAME);
        keys.add(KEY.VOLATILITY_METRICS);
        keys.add(KEY.summary("collect"));
        keys.add(KEY.sentiment("collect"));

        // ── 7 analysts ──
        for (var a : AnalystRegistry.ALL) {
            keys.add(KEY.summary(a.role()));
            keys.add(KEY.sentiment(a.role()));
            keys.add(KEY.confidence(a.role()));
            // NB: KEY.falsifier(role) is deliberately NOT required here — the model may
            // legitimately report no falsification signal, so demanding it would make
            // the completeness gate report a false shortfall on a correct run.
        }

        // ── Quality gate ──
        keys.add(KEY.QUALITY_SUMMARY);
        keys.add(KEY.QUALITY_FAILURE_COUNT);
        keys.add(KEY.summary("quality_gate"));
        keys.add(KEY.sentiment("quality_gate"));

        // ── Assumptions + Manager ──
        keys.add(KEY.summary("assumptions"));
        keys.add(KEY.sentiment("assumptions"));
        keys.add(KEY.summary("manager"));
        keys.add(KEY.sentiment("manager"));
        keys.add(KEY.THESIS);

        // ── Debate (full only) ──
        if (full) {
            int rounds = clampDebateRounds(debateRounds);
            for (int r = 0; r < rounds; r++) {
                for (var side : new String[]{"bull", "bear"}) {
                    String node = side + "_" + r;
                    keys.add(KEY.debate_argument(side, r));
                    keys.add(KEY.debate_conviction(side, r));
                    keys.add(KEY.debate_confidence(side, r));
                    keys.add(KEY.summary(node));
                    keys.add(KEY.sentiment(node));
                }
            }
            // ── Neutral referee — only with debate; 0 rounds leaves it nothing to judge ──
            if (rounds >= 1) {
            keys.add(KEY.NEUTRAL_NET_TILT);
            keys.add(KEY.NEUTRAL_STRONGER_SIDE);
            keys.add(KEY.NEUTRAL_AGREEMENT);
            keys.add(KEY.NEUTRAL_DISAGREEMENT);
            keys.add(KEY.NEUTRAL_BULL_STRONGEST);
            keys.add(KEY.NEUTRAL_BEAR_STRONGEST);
            keys.add(KEY.NEUTRAL_BLIND_SPOTS);
            keys.add(KEY.NEUTRAL_ADVICE);
            keys.add(KEY.NEUTRAL_CONFIDENCE);
            keys.add(KEY.summary("neutral_debate"));
            keys.add(KEY.sentiment("neutral_debate"));
            }
            // ── Catalyst hunter ──
            keys.add(KEY.CATALYST_EVENTS);
            keys.add(KEY.CATALYST_NEAR_TERM_WATCH);
            keys.add(KEY.summary("catalyst"));
            keys.add(KEY.sentiment("catalyst"));
        }

        // ── Observer (BOTH modes) ──
        // The independent review is too valuable to drop in light mode; it runs after
        // the neutral referee in full and straight after assumptions in light.
        keys.add(KEY.OBSERVER_INSIGHT);
        keys.add(KEY.OBSERVER_INVERSION);
        keys.add(KEY.OBSERVER_FLAWS);
        keys.add(KEY.OBSERVER_PRINCIPLES);
        keys.add(KEY.OBSERVER_QUALITY);
        keys.add(KEY.OBSERVER_ADVICE);
        keys.add(KEY.summary("observer"));
        keys.add(KEY.sentiment("observer"));

        // ── Plan + Trader (both modes) ──
        keys.add(KEY.INVESTMENT_PLAN);
        keys.add(KEY.LLM_PLAN_ENTRY_RANGE);
        keys.add(KEY.LLM_PLAN_STOP_LOSS);
        keys.add(KEY.LLM_PLAN_TARGET);
        keys.add(KEY.LLM_PLAN_HORIZON);
        keys.add(KEY.LLM_PLAN_RISK_REWARD);
        keys.add(KEY.summary("plan"));
        keys.add(KEY.sentiment("plan"));
        keys.add(KEY.TRADER_PLAN);
        keys.add(KEY.summary("trader"));
        keys.add(KEY.sentiment("trader"));

        // ── Three-way risk debate (full only) ──
        if (full) {
            for (int r = 0; r < RISK_ROUNDS; r++) {
                keys.add(KEY.summary(riskRoundNodeId(r)));
                keys.add(KEY.sentiment(riskRoundNodeId(r)));
                for (var stance : new String[]{"aggressive", "conservative", "neutral"}) {
                    keys.add(KEY.risk_argument(stance, r));
                    keys.add(KEY.risk_position(stance, r));
                    keys.add(KEY.risk_stop(stance, r));
                    keys.add(KEY.risk_confidence(stance, r));
                }
            }
        }
        return Set.copyOf(keys);
    }

    /**
     * DAG node id for a risk round. The three stances are produced by ONE call per
     * round (see {@code DebateRisk.runAllStances}), so the node granularity is the
     * round, not the stance — the per-stance context keys are unchanged.
     */
    public static String riskRoundNodeId(int round) {
        return "risk_round_" + round;
    }

    /**
     * Clamp a configured round count into the range the graph can route. Config is
     * user-supplied, so an out-of-range value must degrade to a supported count.
     */
    public static int clampDebateRounds(int rounds) {
        if (rounds < 0) return 0;
        return Math.min(rounds, DEBATE_ROUNDS_MAX);
    }

    /** Effective debate rounds for a run, read from its FlowContext. */
    public static int debateRoundsOf(com.jujin.freeway.flow.FlowContext ctx) {
        Object v = ctx.get(DEBATE_ROUNDS_KEY);
        if (v instanceof Number n) return clampDebateRounds(n.intValue());
        if (v instanceof String s) {
            try { return clampDebateRounds(Integer.parseInt(s.strip())); }
            catch (NumberFormatException ignored) { /* fall through */ }
        }
        return DEFAULT_DEBATE_ROUNDS;
    }

    /** Context keys holding the PM's final decision (excluded from pre-PM expectations). */
    public static Set<String> pmKeys() {
        var keys = new LinkedHashSet<String>();
        keys.add(KEY.PM_DECISION);
        keys.add(KEY.PM_CONFIDENCE);
        keys.add(KEY.PM_REASONING);
        keys.add(KEY.PM_POSITION);
        keys.add(KEY.PM_KEY_FACTOR);
        keys.add(KEY.PM_DISSENT_RULING);
        keys.add(KEY.PM_INVALIDATION);
        keys.add(KEY.PM_CONFIDENCE_BASIS);
        keys.add(KEY.summary("pm"));
        keys.add(KEY.sentiment("pm"));
        return Set.copyOf(keys);
    }

    /** Mode string for a run, defaulting to full for unknown/blank values. */
    public static String modeOf(FlowContext ctx) {
        return normalizeMode(ctx.getAs(KEY.MODE));
    }

    /**
     * Canonicalize a mode string: {@code light} stays light, everything else
     * (including the retired {@code medium}) runs full. Applied before the mode
     * reaches the graph so gateway {@code when} conditions always match a branch.
     */
    public static String normalizeMode(String mode) {
        return mode != null && MODE_LIGHT.equalsIgnoreCase(mode.trim()) ? MODE_LIGHT : MODE_FULL;
    }

    /**
     * Fail-fast: the graph's debate/risk round nodes must match the constants
     * above, otherwise marker registration and context reads silently diverge
     * from the DAG definition.
     */
    public static void validate(Graph graph) {
        for (int r = 0; r < DEBATE_ROUNDS_MAX; r++) {
            for (var side : new String[]{"bull", "bear"}) {
                requireNode(graph, side + "_" + r);
            }
        }
        for (int r = 0; r < RISK_ROUNDS; r++) {
            requireNode(graph, riskRoundNodeId(r));
        }
    }

    private static void requireNode(Graph graph, String id) {
        if (!graph.nodes().containsKey(id)) {
            throw new IllegalStateException("Graph is missing expected round node '" + id
                + "'. PipelineContract.DEBATE_ROUNDS_MAX/RISK_ROUNDS ("
                + DEBATE_ROUNDS_MAX + "/" + RISK_ROUNDS
                + ") must match graphs/stock-diagnosis.json.");
        }
    }
}
