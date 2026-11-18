package com.jujin.harness.diagnosis.dag;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.role.RoleCatalog;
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
            case RoleCatalog.NODE_COLLECT -> keys.addAll(java.util.List.of(DiagnosisKeys.CODE, DiagnosisKeys.MARKET, DiagnosisKeys.NAME,
                DiagnosisKeys.VOLATILITY_METRICS, DiagnosisKeys.summary(RoleCatalog.NODE_COLLECT), DiagnosisKeys.sentiment(RoleCatalog.NODE_COLLECT)));
            case RoleCatalog.NODE_QUALITY_GATE -> keys.addAll(java.util.List.of(DiagnosisKeys.QUALITY_SUMMARY,
                DiagnosisKeys.QUALITY_FAILURE_COUNT, DiagnosisKeys.summary(RoleCatalog.NODE_QUALITY_GATE), DiagnosisKeys.sentiment(RoleCatalog.NODE_QUALITY_GATE)));
            case RoleCatalog.ID_MANAGER -> keys.addAll(java.util.List.of(DiagnosisKeys.THESIS,
                DiagnosisKeys.summary(RoleCatalog.ID_MANAGER), DiagnosisKeys.sentiment(RoleCatalog.ID_MANAGER)));
            case RoleCatalog.ID_ASSUMPTIONS -> keys.addAll(java.util.List.of(DiagnosisKeys.summary(RoleCatalog.ID_ASSUMPTIONS),
                DiagnosisKeys.sentiment(RoleCatalog.ID_ASSUMPTIONS)));
            case RoleCatalog.ID_PLAN -> keys.addAll(java.util.List.of(DiagnosisKeys.INVESTMENT_PLAN, DiagnosisKeys.LLM_PLAN_ENTRY_RANGE,
                DiagnosisKeys.LLM_PLAN_STOP_LOSS, DiagnosisKeys.LLM_PLAN_TARGET, DiagnosisKeys.LLM_PLAN_HORIZON,
                DiagnosisKeys.LLM_PLAN_RISK_REWARD, DiagnosisKeys.summary(RoleCatalog.ID_PLAN), DiagnosisKeys.sentiment(RoleCatalog.ID_PLAN)));
            case RoleCatalog.ID_TRADER -> keys.addAll(java.util.List.of(DiagnosisKeys.TRADER_PLAN,
                DiagnosisKeys.summary(RoleCatalog.ID_TRADER), DiagnosisKeys.sentiment(RoleCatalog.ID_TRADER)));
            case RoleCatalog.NODE_NEUTRAL_DEBATE -> keys.addAll(java.util.List.of(DiagnosisKeys.NEUTRAL_NET_TILT,
                DiagnosisKeys.NEUTRAL_STRONGER_SIDE, DiagnosisKeys.NEUTRAL_AGREEMENT, DiagnosisKeys.NEUTRAL_DISAGREEMENT,
                DiagnosisKeys.NEUTRAL_BULL_STRONGEST, DiagnosisKeys.NEUTRAL_BEAR_STRONGEST, DiagnosisKeys.NEUTRAL_BLIND_SPOTS,
                DiagnosisKeys.NEUTRAL_ADVICE, DiagnosisKeys.NEUTRAL_CONFIDENCE,
                DiagnosisKeys.summary(RoleCatalog.NODE_NEUTRAL_DEBATE), DiagnosisKeys.sentiment(RoleCatalog.NODE_NEUTRAL_DEBATE)));
            case RoleCatalog.ID_OBSERVER -> keys.addAll(java.util.List.of(DiagnosisKeys.OBSERVER_INSIGHT, DiagnosisKeys.OBSERVER_INVERSION,
                DiagnosisKeys.OBSERVER_FLAWS, DiagnosisKeys.OBSERVER_PRINCIPLES, DiagnosisKeys.OBSERVER_QUALITY, DiagnosisKeys.OBSERVER_ADVICE,
                DiagnosisKeys.summary(RoleCatalog.ID_OBSERVER), DiagnosisKeys.sentiment(RoleCatalog.ID_OBSERVER)));
            case RoleCatalog.ID_CATALYST -> keys.addAll(java.util.List.of(DiagnosisKeys.CATALYST_EVENTS,
                DiagnosisKeys.CATALYST_NEAR_TERM_WATCH, DiagnosisKeys.summary(RoleCatalog.ID_CATALYST), DiagnosisKeys.sentiment(RoleCatalog.ID_CATALYST)));
            case RoleCatalog.ID_PM -> keys.addAll(java.util.List.of(DiagnosisKeys.PM_DECISION, DiagnosisKeys.PM_CONFIDENCE,
                DiagnosisKeys.PM_REASONING, DiagnosisKeys.PM_POSITION, DiagnosisKeys.PM_KEY_FACTOR, DiagnosisKeys.PM_DISSENT_RULING,
                DiagnosisKeys.PM_INVALIDATION, DiagnosisKeys.PM_CONFIDENCE_BASIS,
                DiagnosisKeys.summary(RoleCatalog.ID_PM), DiagnosisKeys.sentiment(RoleCatalog.ID_PM)));
            case RoleCatalog.NODE_COMPLETENESS -> keys.addAll(java.util.List.of(
                DiagnosisKeys.summary(RoleCatalog.NODE_COMPLETENESS), DiagnosisKeys.sentiment(RoleCatalog.NODE_COMPLETENESS)));
            default -> {
                for (var a : com.jujin.harness.diagnosis.role.AnalystRegistry.ALL) {
                    if (a.role().equals(node)) keys.addAll(java.util.List.of(
                        DiagnosisKeys.summary(node), DiagnosisKeys.sentiment(node), DiagnosisKeys.confidence(node)));
                }
                for (int r = 0; r < DEBATE_ROUNDS_MAX; r++) {
                    for (String side : java.util.List.of("bull", "bear")) {
                        if (node.equals(debateNodeId(side, r))) {
                            keys.addAll(java.util.List.of(DiagnosisKeys.debate_argument(side, r),
                                DiagnosisKeys.debate_conviction(side, r), DiagnosisKeys.debate_confidence(side, r),
                                DiagnosisKeys.summary(node), DiagnosisKeys.sentiment(node)));
                        }
                    }
                }
                for (int r = 0; r < RISK_ROUNDS; r++) {
                    if (node.equals(riskRoundNodeId(r))) {
                        keys.add(DiagnosisKeys.summary(node));
                        keys.add(DiagnosisKeys.sentiment(node));
                        for (String stance : java.util.List.of("aggressive", "conservative", "neutral")) {
                            keys.addAll(java.util.List.of(DiagnosisKeys.risk_argument(stance, r),
                                DiagnosisKeys.risk_position(stance, r), DiagnosisKeys.risk_stop(stance, r),
                                DiagnosisKeys.risk_confidence(stance, r)));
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
        keys.add(DiagnosisKeys.CODE);
        keys.add(DiagnosisKeys.MARKET);
        keys.add(DiagnosisKeys.NAME);
        keys.add(DiagnosisKeys.VOLATILITY_METRICS);
        keys.add(DiagnosisKeys.summary(RoleCatalog.NODE_COLLECT));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.NODE_COLLECT));

        // ── 7 analysts ──
        for (var a : AnalystRegistry.ALL) {
            keys.add(DiagnosisKeys.summary(a.role()));
            keys.add(DiagnosisKeys.sentiment(a.role()));
            keys.add(DiagnosisKeys.confidence(a.role()));
            // NB: DiagnosisKeys.falsifier(role) is deliberately NOT required here — the model may
            // legitimately report no falsification signal, so demanding it would make
            // the completeness gate report a false shortfall on a correct run.
        }

        // ── Quality gate ──
        keys.add(DiagnosisKeys.QUALITY_SUMMARY);
        keys.add(DiagnosisKeys.QUALITY_FAILURE_COUNT);
        keys.add(DiagnosisKeys.summary(RoleCatalog.NODE_QUALITY_GATE));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.NODE_QUALITY_GATE));

        // ── Assumptions + Manager ──
        keys.add(DiagnosisKeys.summary(RoleCatalog.ID_ASSUMPTIONS));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_ASSUMPTIONS));
        keys.add(DiagnosisKeys.summary(RoleCatalog.ID_MANAGER));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_MANAGER));
        keys.add(DiagnosisKeys.THESIS);

        // ── Debate (full only) ──
        if (full) {
            int rounds = clampDebateRounds(debateRounds);
            for (int r = 0; r < rounds; r++) {
                for (var side : new String[]{"bull", "bear"}) {
                    String node = debateNodeId(side, r);
                    keys.add(DiagnosisKeys.debate_argument(side, r));
                    keys.add(DiagnosisKeys.debate_conviction(side, r));
                    keys.add(DiagnosisKeys.debate_confidence(side, r));
                    keys.add(DiagnosisKeys.summary(node));
                    keys.add(DiagnosisKeys.sentiment(node));
                }
            }
            // ── Neutral referee — only with debate; 0 rounds leaves it nothing to judge ──
            if (rounds >= 1) {
            keys.add(DiagnosisKeys.NEUTRAL_NET_TILT);
            keys.add(DiagnosisKeys.NEUTRAL_STRONGER_SIDE);
            keys.add(DiagnosisKeys.NEUTRAL_AGREEMENT);
            keys.add(DiagnosisKeys.NEUTRAL_DISAGREEMENT);
            keys.add(DiagnosisKeys.NEUTRAL_BULL_STRONGEST);
            keys.add(DiagnosisKeys.NEUTRAL_BEAR_STRONGEST);
            keys.add(DiagnosisKeys.NEUTRAL_BLIND_SPOTS);
            keys.add(DiagnosisKeys.NEUTRAL_ADVICE);
            keys.add(DiagnosisKeys.NEUTRAL_CONFIDENCE);
            keys.add(DiagnosisKeys.summary(RoleCatalog.NODE_NEUTRAL_DEBATE));
            keys.add(DiagnosisKeys.sentiment(RoleCatalog.NODE_NEUTRAL_DEBATE));
            }
            // ── Catalyst hunter ──
            keys.add(DiagnosisKeys.CATALYST_EVENTS);
            keys.add(DiagnosisKeys.CATALYST_NEAR_TERM_WATCH);
            keys.add(DiagnosisKeys.summary(RoleCatalog.ID_CATALYST));
            keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_CATALYST));
        }

        // ── Observer (BOTH modes) ──
        // The independent review is too valuable to drop in light mode; it runs after
        // the neutral referee in full and straight after assumptions in light.
        keys.add(DiagnosisKeys.OBSERVER_INSIGHT);
        keys.add(DiagnosisKeys.OBSERVER_INVERSION);
        keys.add(DiagnosisKeys.OBSERVER_FLAWS);
        keys.add(DiagnosisKeys.OBSERVER_PRINCIPLES);
        keys.add(DiagnosisKeys.OBSERVER_QUALITY);
        keys.add(DiagnosisKeys.OBSERVER_ADVICE);
        keys.add(DiagnosisKeys.summary(RoleCatalog.ID_OBSERVER));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_OBSERVER));

        // ── Plan + Trader (both modes) ──
        keys.add(DiagnosisKeys.INVESTMENT_PLAN);
        keys.add(DiagnosisKeys.LLM_PLAN_ENTRY_RANGE);
        keys.add(DiagnosisKeys.LLM_PLAN_STOP_LOSS);
        keys.add(DiagnosisKeys.LLM_PLAN_TARGET);
        keys.add(DiagnosisKeys.LLM_PLAN_HORIZON);
        keys.add(DiagnosisKeys.LLM_PLAN_RISK_REWARD);
        keys.add(DiagnosisKeys.summary(RoleCatalog.ID_PLAN));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_PLAN));
        keys.add(DiagnosisKeys.TRADER_PLAN);
        keys.add(DiagnosisKeys.summary(RoleCatalog.ID_TRADER));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_TRADER));

        // ── Three-way risk debate (full only) ──
        if (full) {
            for (int r = 0; r < RISK_ROUNDS; r++) {
                keys.add(DiagnosisKeys.summary(riskRoundNodeId(r)));
                keys.add(DiagnosisKeys.sentiment(riskRoundNodeId(r)));
                for (var stance : new String[]{"aggressive", "conservative", "neutral"}) {
                    keys.add(DiagnosisKeys.risk_argument(stance, r));
                    keys.add(DiagnosisKeys.risk_position(stance, r));
                    keys.add(DiagnosisKeys.risk_stop(stance, r));
                    keys.add(DiagnosisKeys.risk_confidence(stance, r));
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
        keys.add(DiagnosisKeys.PM_DECISION);
        keys.add(DiagnosisKeys.PM_CONFIDENCE);
        keys.add(DiagnosisKeys.PM_REASONING);
        keys.add(DiagnosisKeys.PM_POSITION);
        keys.add(DiagnosisKeys.PM_KEY_FACTOR);
        keys.add(DiagnosisKeys.PM_DISSENT_RULING);
        keys.add(DiagnosisKeys.PM_INVALIDATION);
        keys.add(DiagnosisKeys.PM_CONFIDENCE_BASIS);
        keys.add(DiagnosisKeys.summary(RoleCatalog.ID_PM));
        keys.add(DiagnosisKeys.sentiment(RoleCatalog.ID_PM));
        return Set.copyOf(keys);
    }

    /** Mode string for a run, defaulting to full for unknown/blank values. */
    public static String modeOf(FlowContext ctx) {
        return normalizeMode(ctx.getAs(DiagnosisKeys.MODE));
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
