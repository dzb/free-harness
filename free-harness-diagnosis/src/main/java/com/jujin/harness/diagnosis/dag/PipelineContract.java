package com.jujin.harness.diagnosis.dag;

import com.jujin.harness.diagnosis.AnalystRegistry;
import com.jujin.harness.diagnosis.prompt.RoleCatalog;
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
     * Maximum bull/bear debate rounds defined in the graph (debate_bull_0..debate_bull_N-1).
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
            case RoleCatalog.NODE_COLLECT -> keys.addAll(java.util.List.of(KEY.CODE, KEY.MARKET, KEY.NAME,
                KEY.VOLATILITY_METRICS, KEY.summary(RoleCatalog.NODE_COLLECT), KEY.sentiment(RoleCatalog.NODE_COLLECT)));
            case RoleCatalog.NODE_QUALITY_GATE -> keys.addAll(java.util.List.of(KEY.QUALITY_SUMMARY,
                KEY.QUALITY_FAILURE_COUNT, KEY.summary(RoleCatalog.NODE_QUALITY_GATE), KEY.sentiment(RoleCatalog.NODE_QUALITY_GATE)));
            case RoleCatalog.ID_MANAGER -> keys.addAll(java.util.List.of(KEY.THESIS,
                KEY.summary(RoleCatalog.ID_MANAGER), KEY.sentiment(RoleCatalog.ID_MANAGER)));
            case RoleCatalog.ID_ASSUMPTIONS -> keys.addAll(java.util.List.of(KEY.summary(RoleCatalog.ID_ASSUMPTIONS),
                KEY.sentiment(RoleCatalog.ID_ASSUMPTIONS)));
            case RoleCatalog.ID_PLAN -> keys.addAll(java.util.List.of(KEY.INVESTMENT_PLAN, KEY.LLM_PLAN_ENTRY_RANGE,
                KEY.LLM_PLAN_STOP_LOSS, KEY.LLM_PLAN_TARGET, KEY.LLM_PLAN_HORIZON,
                KEY.LLM_PLAN_RISK_REWARD, KEY.summary(RoleCatalog.ID_PLAN), KEY.sentiment(RoleCatalog.ID_PLAN)));
            case RoleCatalog.ID_TRADER -> keys.addAll(java.util.List.of(KEY.TRADER_PLAN,
                KEY.summary(RoleCatalog.ID_TRADER), KEY.sentiment(RoleCatalog.ID_TRADER)));
            case RoleCatalog.NODE_NEUTRAL_DEBATE -> keys.addAll(java.util.List.of(KEY.NEUTRAL_NET_TILT,
                KEY.NEUTRAL_STRONGER_SIDE, KEY.NEUTRAL_AGREEMENT, KEY.NEUTRAL_DISAGREEMENT,
                KEY.NEUTRAL_BULL_STRONGEST, KEY.NEUTRAL_BEAR_STRONGEST, KEY.NEUTRAL_BLIND_SPOTS,
                KEY.NEUTRAL_ADVICE, KEY.NEUTRAL_CONFIDENCE,
                KEY.summary(RoleCatalog.NODE_NEUTRAL_DEBATE), KEY.sentiment(RoleCatalog.NODE_NEUTRAL_DEBATE)));
            case RoleCatalog.ID_OBSERVER -> keys.addAll(java.util.List.of(KEY.OBSERVER_INSIGHT, KEY.OBSERVER_INVERSION,
                KEY.OBSERVER_FLAWS, KEY.OBSERVER_PRINCIPLES, KEY.OBSERVER_QUALITY, KEY.OBSERVER_ADVICE,
                KEY.summary(RoleCatalog.ID_OBSERVER), KEY.sentiment(RoleCatalog.ID_OBSERVER)));
            case RoleCatalog.ID_CATALYST -> keys.addAll(java.util.List.of(KEY.CATALYST_EVENTS,
                KEY.CATALYST_NEAR_TERM_WATCH, KEY.summary(RoleCatalog.ID_CATALYST), KEY.sentiment(RoleCatalog.ID_CATALYST)));
            case RoleCatalog.ID_PM -> keys.addAll(java.util.List.of(KEY.PM_DECISION, KEY.PM_CONFIDENCE,
                KEY.PM_REASONING, KEY.PM_POSITION, KEY.PM_KEY_FACTOR, KEY.PM_DISSENT_RULING,
                KEY.PM_INVALIDATION, KEY.PM_CONFIDENCE_BASIS,
                KEY.summary(RoleCatalog.ID_PM), KEY.sentiment(RoleCatalog.ID_PM)));
            case RoleCatalog.NODE_COMPLETENESS -> keys.addAll(java.util.List.of(
                KEY.summary(RoleCatalog.NODE_COMPLETENESS), KEY.sentiment(RoleCatalog.NODE_COMPLETENESS)));
            default -> {
                for (var a : com.jujin.harness.diagnosis.AnalystRegistry.ALL) {
                    if (a.role().equals(node)) keys.addAll(java.util.List.of(
                        KEY.summary(node), KEY.sentiment(node), KEY.confidence(node)));
                }
                for (int r = 0; r < DEBATE_ROUNDS_MAX; r++) {
                    for (String side : java.util.List.of("bull", "bear")) {
                        if (node.equals(debateNodeId(side, r))) {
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
        keys.add(KEY.summary(RoleCatalog.NODE_COLLECT));
        keys.add(KEY.sentiment(RoleCatalog.NODE_COLLECT));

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
        keys.add(KEY.summary(RoleCatalog.NODE_QUALITY_GATE));
        keys.add(KEY.sentiment(RoleCatalog.NODE_QUALITY_GATE));

        // ── Assumptions + Manager ──
        keys.add(KEY.summary(RoleCatalog.ID_ASSUMPTIONS));
        keys.add(KEY.sentiment(RoleCatalog.ID_ASSUMPTIONS));
        keys.add(KEY.summary(RoleCatalog.ID_MANAGER));
        keys.add(KEY.sentiment(RoleCatalog.ID_MANAGER));
        keys.add(KEY.THESIS);

        // ── Debate (full only) ──
        if (full) {
            int rounds = clampDebateRounds(debateRounds);
            for (int r = 0; r < rounds; r++) {
                for (var side : new String[]{"bull", "bear"}) {
                    String node = debateNodeId(side, r);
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
            keys.add(KEY.summary(RoleCatalog.NODE_NEUTRAL_DEBATE));
            keys.add(KEY.sentiment(RoleCatalog.NODE_NEUTRAL_DEBATE));
            }
            // ── Catalyst hunter ──
            keys.add(KEY.CATALYST_EVENTS);
            keys.add(KEY.CATALYST_NEAR_TERM_WATCH);
            keys.add(KEY.summary(RoleCatalog.ID_CATALYST));
            keys.add(KEY.sentiment(RoleCatalog.ID_CATALYST));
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
        keys.add(KEY.summary(RoleCatalog.ID_OBSERVER));
        keys.add(KEY.sentiment(RoleCatalog.ID_OBSERVER));

        // ── Plan + Trader (both modes) ──
        keys.add(KEY.INVESTMENT_PLAN);
        keys.add(KEY.LLM_PLAN_ENTRY_RANGE);
        keys.add(KEY.LLM_PLAN_STOP_LOSS);
        keys.add(KEY.LLM_PLAN_TARGET);
        keys.add(KEY.LLM_PLAN_HORIZON);
        keys.add(KEY.LLM_PLAN_RISK_REWARD);
        keys.add(KEY.summary(RoleCatalog.ID_PLAN));
        keys.add(KEY.sentiment(RoleCatalog.ID_PLAN));
        keys.add(KEY.TRADER_PLAN);
        keys.add(KEY.summary(RoleCatalog.ID_TRADER));
        keys.add(KEY.sentiment(RoleCatalog.ID_TRADER));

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

    /** 辩论节点 id（debate_bull_0 / debate_bear_3）——与图 JSON 全等。 */
    public static String debateNodeId(String side, int round) {
        return "debate_" + side + "_" + round;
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
        keys.add(KEY.summary(RoleCatalog.ID_PM));
        keys.add(KEY.sentiment(RoleCatalog.ID_PM));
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
    /** 流程节点白名单（无角色身份但合法的 activity 节点）——图校验引用。 */
    private static final java.util.Set<String> FLOW_NODES = java.util.Set.of(
        RoleCatalog.NODE_COLLECT, RoleCatalog.NODE_QUALITY_GATE, RoleCatalog.NODE_COMPLETENESS,
        RoleCatalog.NODE_NEUTRAL_DEBATE);

    public static void validate(Graph graph) {
        // 角色/流程节点完整性（2026-11-17 设计）：改名漏一处会静默产出空 KEY——
        // 每个 activity 节点 id 必须能解析到 RoleCatalog 角色、流程白名单、辩论/风险
        // 轮次或 ask_ 追问节点，否则 fail-fast。
        for (var n : graph.nodes().values()) {
            String id = n.id();
            boolean known = RoleCatalog.byId(id) != null || FLOW_NODES.contains(id)
                || id.startsWith("debate_") || id.startsWith("risk_round_")
                || id.startsWith("ask_") || id.startsWith("mode_gate_")
                || id.equals("start") || id.equals("end")
                || id.equals("fork") || id.equals("join");
            if (!known) {
                throw new IllegalStateException("Graph node '" + id
                    + "' 未注册到 RoleCatalog/流程白名单——改名漏改或新节点未登记（"
                    + "否则其产出 KEY 无人消费，静默丢数据）");
            }
        }
        for (int r = 0; r < DEBATE_ROUNDS_MAX; r++) {
            for (var side : new String[]{"bull", "bear"}) {
                requireNode(graph, debateNodeId(side, r));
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
