package com.jujin.harness.diagnosis.dag;
import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.diagnosis.analyst.AnalystBase;

/**
 * FlowContext key constants — the DAG's data contract.
 *
 * <p>Convention: separator is always {@code _} (underscore), never hyphen.
 * <p>Prefix rules:
 * <ul>
 *   <li>{@code llm_} — LLM output field in prompt JSON (read via NodeOutput.nv)</li>
 *   <li>{@code pm_} — final PM decision stored in FlowContext</li>
 *   <li>{@code observer_} / {@code neutral_} — other LLM-consumer storage</li>
 *   <li>{@code plan_} / {@code trader_} — intermediate node outputs</li>
 *   <li>{@code error_} — error-capture (debug only)</li>
 *   <li>no prefix — system-injected data ({@code code}, {@code bars}, …)</li>
 * </ul>
 * <p>Multi-round debate/risk outputs use dynamic helpers ({@code debate_*}, {@code risk_*})
 * that embed round/stance into the key with {@code _} separators.
 */
public final class DiagnosisKeys {

    private DiagnosisKeys() {}

    // ── Input / setup ───────────────────────────────────
    public static final String CODE = "code";
    public static final String MARKET = "market";
    public static final String MODE = "mode";
    public static final String LISTENER = "listener";
    public static final String BACKTEST_DATE = "backtest_date";
    public static final String NAME = "name";
    public static final String DATA_SESSION = "data_session";
    public static final String DATA_STORE = "data_store";

    // ── StockIdentity / StockInfo ─────────────────────────
    public static final String STOCK_IDENTITY = "stock_identity";
    public static final String STOCK_INFO = "stock_info";

    // ── Raw data ────────────────────────────────────────
    public static final String BARS = "bars";
    public static final String VOLATILITY_METRICS = "volatility_metrics";
    /** Host-computed AnalysisEvidencePack for this run (set by DiagnosisRunService). */
    public static final String ANALYSIS_EVIDENCE = "analysis_evidence_pack";
    public static final String TECHNICAL_SUMMARY = "technical_summary";
    public static final String WEEKLY_SUMMARY = "weekly_summary";
    public static final String MONTHLY_SUMMARY = "monthly_summary";

    // ── Invest style context ──────────────────────────────
    public static final String INVEST_STYLE_CTX = "invest_style_ctx";
    public static final String INVEST_STYLE_ID = "invest_style_id";

    // ── Requesting account ────────────────────────────────
    //    缺省（null/blank）= 无账户上下文：长期记忆召回取账户并集。
    public static final String ACCOUNT_ID = "account_id";

    // ── 外部附件上下文（深度诊断带报告/截图）───────────────
    //    调用方抽取好的文本（≤8K）；ResearchManager 注入 prompt。DAG 无多模态面。
    public static final String ATTACHMENT_CONTEXT = "attachment_context";

    // ── Quality gate ────────────────────────────────────
    public static final String QUALITY_SUMMARY = "quality_summary";
    public static final String QUALITY_FAILURE_COUNT = "quality_failure_count";

    // ── Thesis ──────────────────────────────────────────
    public static final String THESIS = "thesis";
    /**
     * 论点压缩视图（block delta 传输层）— manager 与 thesis 同一次调用产出。
     * 下游节点（assumptions/catalyst/neutral/risk/observer）默认消费本键，
     * 只有真正需要完整论证的节点（plan/trader/PM）读 {@link #THESIS} 全文。
     * 目的：thesis 全文被 8 处重复读取，是 DAG prompt token 的最大浪费。
     */
    public static final String THESIS_DIGEST = "thesis_digest";
    /** Prompt JSON 字段名：manager 输出的论点摘要。 */
    public static final String LLM_THESIS_DIGEST = "llm_thesis_digest";

    // ── Investment plan ─────────────────────────────────
    public static final String INVESTMENT_PLAN = "investment_plan";

    // ── Trading plan ────────────────────────────────────
    public static final String TRADER_PLAN = "trader_plan";

    // ── Final PM decision ───────────────────────────────
    public static final String PM_DECISION = "pm_decision";
    public static final String PM_CONFIDENCE = "pm_confidence";
    public static final String PM_REASONING = "pm_reasoning";
    public static final String PM_POSITION = "pm_position";
    /** The single decisive factor behind the call. */
    public static final String PM_KEY_FACTOR = "pm_key_factor";
    /** PM's ruling on the core disagreement flagged by the neutral referee. */
    public static final String PM_DISSENT_RULING = "pm_dissent_ruling";
    /** What observable price/event/data would invalidate this call. */
    public static final String PM_INVALIDATION = "pm_invalidation";
    /** Basis for the confidence number (anchored, not free-form). */
    public static final String PM_CONFIDENCE_BASIS = "pm_confidence_basis";

    // ── Assumption extraction ───────────────────────────
    public static final String ASSUMPTIONS = "assumptions";
    public static final String ASSUMPTION_RISKS = "assumption_risks";

    // ── Neutral debate referee ──────────────────────────
    public static final String NEUTRAL_NET_TILT = "neutral_net_tilt";
    public static final String NEUTRAL_STRONGER_SIDE = "neutral_stronger_side";
    public static final String NEUTRAL_AGREEMENT = "neutral_agreement";
    public static final String NEUTRAL_DISAGREEMENT = "neutral_disagreement";
    public static final String NEUTRAL_BULL_STRONGEST = "neutral_bull_strongest";
    public static final String NEUTRAL_BEAR_STRONGEST = "neutral_bear_strongest";
    public static final String NEUTRAL_BLIND_SPOTS = "neutral_blind_spots";
    public static final String NEUTRAL_ADVICE = "neutral_advice";
    public static final String NEUTRAL_CONFIDENCE = "neutral_confidence";

    // ── Observer (Zhuangzi-style philosophical review) ──────
    public static final String OBSERVER_INSIGHT = "observer_insight";
    public static final String OBSERVER_INVERSION = "observer_inversion";
    public static final String OBSERVER_FLAWS = "observer_flaws";
    public static final String OBSERVER_PRINCIPLES = "observer_principles";
    public static final String OBSERVER_QUALITY = "observer_quality";
    public static final String OBSERVER_ADVICE = "observer_advice";

    // ── LLM output fields (prompt JSON contract) ────────
    //    Read from LLM response via NodeOutput.nv(r, DiagnosisKeys.LLM_*, default).
    //    Stored in FlowContext under the corresponding scoped key.

    public static final String LLM_THESIS = "llm_thesis";
    public static final String LLM_CONFLICTS = "llm_conflicts";
    public static final String THESIS_CONFLICTS = "thesis_conflicts";
    public static final String LLM_OVERALL_SENTIMENT = "llm_overall_sentiment";

    // ── 分析师报告 JSON 契约核心键（7 角色共用；emit=prompt 文本，consume=下方常量）──
    // 2026-11-17 单源化：此前 emit（persona 文本块）/consume（AnalystBase）/过滤
    // （CONSUMED_KEYS）三处字面量各写一份，且 CONSUMED_KEYS 漏 llm_digest
    public static final String LLM_ROLE = "llm_role";
    public static final String LLM_FALSIFIER = "llm_falsifier";

    public static final String LLM_PM_DECISION = "llm_pm_decision";
    public static final String LLM_PM_CONFIDENCE = "llm_pm_confidence";
    public static final String LLM_PM_REASONING = "llm_pm_reasoning";
    public static final String LLM_PM_POSITION = "llm_pm_position";
    // 2026-11-17 补常量：此前 prompt 侧写键名、DiagnosisGraph 消费侧用字面量，两份无校验
    // （PmOutputContract 双路径单源 + PmContractTest 钉住后，增删字段在契约表一处完成）
    public static final String LLM_PM_KEY_FACTOR = "llm_pm_key_factor";
    public static final String LLM_PM_DISSENT_RULING = "llm_pm_dissent_ruling";
    public static final String LLM_PM_INVALIDATION = "llm_pm_invalidation";
    public static final String LLM_PM_CONFIDENCE_BASIS = "llm_pm_confidence_basis";

    // ── Plan structured fields (parsed from LLM output, used by Trader/PM) ──
    public static final String LLM_PLAN = "llm_plan";
    public static final String LLM_PLAN_OVERALL_BIAS = "llm_plan_overall_bias";
    public static final String LLM_PLAN_ENTRY_RANGE = "llm_plan_entry_range";
    public static final String LLM_PLAN_STOP_LOSS = "llm_plan_stop_loss";
    public static final String LLM_PLAN_TARGET = "llm_plan_target";
    public static final String LLM_PLAN_HORIZON = "llm_plan_horizon";
    public static final String LLM_PLAN_CATALYSTS = "llm_plan_catalysts";
    public static final String LLM_PLAN_RISK_REWARD = "llm_plan_risk_reward";

    public static final String LLM_TRADER_STRATEGY = "llm_trader_strategy";

    public static final String LLM_NEUTRAL_NET_TILT = "llm_neutral_net_tilt";
    public static final String LLM_NEUTRAL_STRONGER_SIDE = "llm_neutral_stronger_side";
    public static final String LLM_NEUTRAL_AGREEMENT = "llm_neutral_agreement";
    public static final String LLM_NEUTRAL_DISAGREEMENT = "llm_neutral_disagreement";
    public static final String LLM_NEUTRAL_BULL_STRONGEST = "llm_neutral_bull_strongest";
    public static final String LLM_NEUTRAL_BEAR_STRONGEST = "llm_neutral_bear_strongest";
    public static final String LLM_NEUTRAL_BLIND_SPOTS = "llm_neutral_blind_spots";
    public static final String LLM_NEUTRAL_ADVICE = "llm_neutral_advice";
    public static final String LLM_NEUTRAL_CONFIDENCE = "llm_neutral_confidence";

    public static final String LLM_OBSERVER_INSIGHT = "llm_observer_insight";
    public static final String LLM_OBSERVER_INVERSION = "llm_observer_inversion";
    public static final String LLM_OBSERVER_FLAWS = "llm_observer_flaws";
    public static final String LLM_OBSERVER_PRINCIPLES = "llm_observer_principles";
    public static final String LLM_OBSERVER_QUALITY = "llm_observer_quality";
    public static final String LLM_OBSERVER_ADVICE = "llm_observer_advice";

    // Debate / risk generic outputs (reused each round — stored under round-specific ctx key)
    public static final String LLM_DEBATE_ARGUMENT = "llm_debate_argument";
    public static final String LLM_DEBATE_CONVICTION = "llm_debate_conviction";
    public static final String LLM_DEBATE_CONFIDENCE = "llm_debate_confidence";
    public static final String LLM_DEBATE_REBUTTAL = "llm_debate_rebuttal";
    public static final String LLM_DEBATE_PRICE_PATH = "llm_debate_price_path";
    public static final String LLM_RISK_ARGUMENT = "llm_risk_argument";
    public static final String LLM_RISK_POSITION = "llm_risk_position";
    public static final String LLM_RISK_CONFIDENCE = "llm_risk_confidence";
    public static final String LLM_RISK_STOP = "llm_risk_stop";

    // Analyst generic outputs (LLM prompt JSON field names)
    public static final String LLM_SENTIMENT = "llm_sentiment";
    public static final String LLM_SUMMARY = "llm_summary";
    /**
     * 分析师要点摘要（≤150 字，2026-11-16 传输层）：manager 通读用，
     * 完整报告（LLM_SUMMARY）留给 ask_analyst 追问与审计。
     */
    public static final String LLM_DIGEST = "llm_digest";
    public static final String LLM_CONFIDENCE = "llm_confidence";
    /** 7 角色输出 JSON 的公共键全集（各 persona 另有域专属键）——契约测试与
     *  AnalystBase.CONSUMED_KEYS 引用。声明置于全部成员常量之后（前向引用限制）。 */
    public static final java.util.List<String> ANALYST_CORE_KEYS = java.util.List.of(
        LLM_ROLE, LLM_SENTIMENT, LLM_SUMMARY, LLM_DIGEST, LLM_CONFIDENCE, LLM_FALSIFIER);

    // Reflection
    public static final String LLM_REFLECTION_VERDICT = "llm_reflection_verdict";
    public static final String LLM_REFLECTION_THESIS_BREAKDOWN = "llm_reflection_thesis_breakdown";
    public static final String LLM_REFLECTION_LESSONS = "llm_reflection_lessons";
    public static final String LLM_REFLECTION_CONFIDENCE_DELTA = "llm_reflection_confidence_delta";
    public static final String LLM_REFLECTION_CONTINUITY = "llm_reflection_continuity";

    // Catalyst hunter
    public static final String LLM_CATALYST_SUMMARY = "llm_catalyst_summary";
    public static final String LLM_CATALYST_IDENTIFIED = "llm_catalyst_identified";
    public static final String LLM_CATALYST_NEAR_TERM = "llm_catalyst_near_term";

    // Assumption extractor
    public static final String LLM_ASSUMPTION_SUMMARY = "llm_assumption_summary";
    public static final String LLM_CRITICAL_ASSUMPTIONS = "llm_critical_assumptions";
    public static final String LLM_ASSUMPTION_KEY_RISKS = "llm_assumption_key_risks";
    public static final String LLM_ASSUMPTION_QUALITY = "llm_assumption_quality";

    // ── Error capture (debeggability) ───────────────────
    public static final String ERROR_COLLECT = "error_collect";
    public static final String ERROR_QUALITY_GATE = "error_quality_gate";
    public static final String ERROR_PM = "error_pm";
    public static final String ERROR_PLAN = "error_plan";
    public static final String ERROR_TRADER = "error_trader";
    public static final String ERROR_NEUTRAL_DEBATE = "error_neutral_debate";
    public static final String ERROR_MANAGER = "error_manager";
    public static final String ERROR_CATALYST = "error_catalyst";
    public static final String ERROR_ASSUMPTIONS = "error_assumptions";

    // ── Intermediate data (stashed in FlowContext) ────────
    public static final String QUOTE_PE = "quote_pe";
    public static final String QUOTE_PE_TTM = "quote_pe_ttm";
    public static final String QUOTE_PB = "quote_pb";

    // ── Catalyst hunter outputs ───────────────────────────
    public static final String CATALYST_EVENTS = "catalyst_events";
    public static final String CATALYST_NEAR_TERM_WATCH = "catalyst_near_term_watch";

    /** 结构化财务全景 — FundamentalsAnalyst 注入, Manager/PM 消费 */
    public static final String STRUCTURED_FINANCIALS = "structured_financials";

    // ═══════════════════════════════════════════════════════
    // Dynamic key helpers — underscore separator
    // ═══════════════════════════════════════════════════════

    /**
     * Generic node output summary key: {@code node + "_summary"}. Shared by NodeOutput & checkpoint.
     */
    public static String summary(String node) {
        return node + "_summary";
    }

    /** 分析师要点摘要键：{@code node + "_digest"}（传输层，manager 通读）。 */
    public static String digest(String node) {
        return node + "_digest";
    }

    /**
     * Generic node output sentiment key: {@code node + "_sentiment"}. Shared by NodeOutput & checkpoint.
     */
    public static String sentiment(String node) {
        return node + "_sentiment";
    }

    /**
     * Generic node confidence key: {@code node + "_confidence"}.
     * Stores self-assessed confidence (0-100) from analyst and debate nodes.
     */
    public static String confidence(String node) {
        return node + "_confidence";
    }

    /**
     * Generic node error key: {@code "error_" + node}. Mirrors DiagnosisInterceptor read side.
     * Replaces ad-hoc {@code node + "_error"} (suffix) which did not match interceptor reads.
     */
    /** 分析师报告中"四个已消费字段之外"的结构化证据 (keyLevels/trendStage/估值估算…) —
     *  付费生成过但曾被丢弃; 现入槽供 PM 先验表引用（审计 1.3/G2）。 */
    public static String evidence(String node) {
        return "evidence_" + node;
    }

    public static String error(String node) {
        return "error_" + node;
    }

    /** FlowContext key for a debate-round argument: e.g. {@code bull_0_argument}. */
    public static String debate_argument(String side, int round) {
        return side + "_" + round + "_argument";
    }

    /** FlowContext key for a debate-round conviction: e.g. {@code bear_1_conviction}. */
    public static String debate_conviction(String side, int round) {
        return side + "_" + round + "_conviction";
    }
    /** FlowContext key for a debate-round confidence: e.g. {@code bull_1_confidence}. */
    public static String debate_confidence(String side, int round) {
        return side + "_" + round + "_confidence";
    }

    /** FlowContext key for a debate-round point-by-point rebuttal. */
    public static String debate_rebuttal(String side, int round) {
        return side + "_" + round + "_rebuttal";
    }

    /** FlowContext key for a debate-round 3-tier price path (bull/base/bear). */
    public static String debate_price_path(String side, int round) {
        return side + "_" + round + "_price_path";
    }

    /** FlowContext key for an LLM-reported falsification signal (per analyst node). */
    public static String falsifier(String node) {
        return node + "_falsifier";
    }

    /**
     * FlowContext key for a risk-round argument, e.g. {@code risk_aggressive_0_argument}.
     * All three stances for a round are produced by one DAG node
     * ({@link PipelineContract#riskRoundNodeId}), so stance is part of the key only.
     */
    public static String risk_argument(String stance, int round) {
        return "risk_" + stance + "_" + round + "_argument";
    }

    /** FlowContext key for a risk-round position suggestion. */
    public static String risk_position(String stance, int round) {
        return "risk_" + stance + "_" + round + "_position";
    }

    /** FlowContext key for a risk-round stop-loss suggestion. */
    public static String risk_stop(String stance, int round) {
        return "risk_" + stance + "_" + round + "_stop";
    }

    /** FlowContext key for a risk-round confidence: e.g. {@code risk_aggressive_0_confidence}. */
    public static String risk_confidence(String stance, int round) {
        return "risk_" + stance + "_" + round + "_confidence";
    }
}
