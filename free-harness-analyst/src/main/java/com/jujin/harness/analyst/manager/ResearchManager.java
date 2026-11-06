package com.jujin.harness.analyst.manager;

import com.jujin.harness.analyst.analyst.Analyst;
import com.jujin.harness.analyst.AnalystRegistry;
import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.dag.NodeOutput;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.prompt.MarketLabels;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.ability.AbilityRegistry;
import com.jujin.harness.data.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.data.ability.AgentSpec;
import com.jujin.harness.data.store.DataSession;
import com.jujin.harness.data.tools.ToolDef;
import com.jujin.harness.data.tools.ToolRuntime;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 研究经理 — 诊断管线的综合节点，也是概念模型里第一个显式 Agent：
 * 工具面不是手写清单，而是 {@link AgentSpec}（选择结果）从能力池
 * {@link AbilityRegistry} 解析出来的组合。
 *
 * <pre>
 * RESEARCH_MANAGER = market-data（行情/基本面） + web-research（联网核验）
 *                  + mcp-external（外部 MCP 工具）
 * </pre>
 *
 * <p>执行统一经 {@link ToolRuntime}（权限裁决 + 循环守卫）——本类不再
 * if/else 分发工具，也不再见手写 schema。
 */
public final class ResearchManager {

    private static final Logger LOG = LoggerFactory.getLogger(ResearchManager.class);

    /** Agent = 选择结果：从能力池选出的组合（M:N with Ability）。 */
    static final AgentSpec SPEC = AgentSpec.of("research-manager", "研究经理",
        List.of("orchestration", "market-data", "web-research", "mcp-external"));

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;
    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;

    @Inject
    public ResearchManager(@Inject("deep") LlmClient deepLlm, DiagnosisMemory memory,
                           AbilityRegistry abilities, ToolRuntime toolRuntime) {
        this.deepLlm = deepLlm;
        this.memory = memory;
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
    }

    private static String buildSynthesisInput(FlowContext ctx) {
        Integer failures = ctx.getAs(KEY.QUALITY_FAILURE_COUNT);
        var sb = new StringBuilder();
        // 结构化财务全景 — 来自 FundamentalsAnalyst
        String financials = ctx.<String>getAs(KEY.STRUCTURED_FINANCIALS);
        if (financials != null && !financials.isBlank())
            sb.append(financials).append('\n');
        if (failures != null && failures > 0)
            sb.append("⚠️ 数据质量: ").append(failures)
              .append(" 份分析师报告未通过质量检查, 请降低对应报告的权重\n\n");
        // Inject investment style as system-level guidance
        String styleCtx = ctx.<String>getAs(KEY.INVEST_STYLE_CTX);
        if (styleCtx != null && !styleCtx.isBlank())
            sb.append(styleCtx).append("\n\n");
        // Analyst weighting table — translate role IDs to Chinese labels
        sb.append("=== 分析师权重 (投资风格指定) ===\n");
        sb.append("| 分析维度 | 权重 | 权重含义 |\n");
        sb.append("|----------|------|----------|\n");
        for (var a : AnalystRegistry.ALL) {
            double w = AnalystRegistry.weightFor(a.role(), styleCtx);
            String tier = w >= 1.3 ? "★★★ 核心参考" : w >= 0.9 ? "★★ 正常参考" : "★ 辅助参考";
            sb.append("| ").append(a.label()).append(" | ").append("%.1f".formatted(w)).append(" | ").append(tier).append(" |\n");
        }
        sb.append("\n请严格按权重综合——高权重报告的意见优先采纳，低权重报告仅作为背景信息。\n\n");
        for (var a : AnalystRegistry.ALL) {
            String report = NodeOutput.output(ctx, a.role());
            sb.append(a.label()).append(" (权重 ").append("%.1f".formatted(AnalystRegistry.weightFor(a.role(), styleCtx))).append("):\n")
              .append(report != null ? report : "无").append("\n");
            // Falsification signal — tells the manager what would break this view
            String falsifier = ctx.<String>getAs(KEY.falsifier(a.role()));
            if (falsifier != null && !falsifier.isBlank())
                sb.append("  [该分析师自述的证伪条件: ").append(falsifier).append("]\n");
            sb.append("\n");
        }
        return sb.toString();
    }

    public void synthesize(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);

        LOG.info("Research manager synthesizing for {}@{}", code, market);

        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, "manager");
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }
        String ctx2 = memCtx + buildSynthesisInput(ctx);

        // Agent(选择结果) + 本次运行绑定 → 工具面
        toolRuntime.resetRun();   // 守卫是进程级单例，状态不跨 run 串
        // 追问所需上下文：分析师原报告 + SSE 监听 + 风格上下文（编排能力消费）
        var reports = new java.util.LinkedHashMap<String, String>();
        for (var a : com.jujin.harness.analyst.AnalystRegistry.ALL) {
            String report = NodeOutput.output(ctx, a.role());
            if (report != null && !report.isBlank()) reports.put("analyst-" + a.role().replace("role_", ""), report);
        }
        var run = Ability.Bindings.of(java.util.Map.of(
            "code", code != null ? code : "",
            "market", market != null ? market : Market.CN,
            "session", session,
            "reports", reports,
            "listener", ctx.<com.jujin.harness.analyst.DiagnosisEvent.Listener>getAs(KEY.LISTENER),
            "styleCtx", ctx.<String>getAs(KEY.INVEST_STYLE_CTX) != null
                ? ctx.<String>getAs(KEY.INVEST_STYLE_CTX) : "",
            "marketLabel", com.jujin.harness.analyst.prompt.MarketLabels.marketLabel(market)));
        ToolFace face = abilities.resolve(SPEC, run);

        try {
            LlmClient.ToolExecutor executor = (toolName, args) ->
                toolRuntime.dispatch(face, toolName, args);
            JsonObject t = deepLlm.chatWithTools(
                prompt(market, face), ctx2, face.tools(), executor, 3);
            String thesisText = NodeOutput.nv(t, KEY.LLM_THESIS, ctx2);
            ctx.put(KEY.THESIS, thesisText);
            // Store identified conflicts for debate seeding
            if (t.get(KEY.LLM_CONFLICTS) != null) {
                ctx.put(KEY.THESIS_CONFLICTS, t.get(KEY.LLM_CONFLICTS).toString());
            }
            NodeOutput.put(ctx, "manager", thesisText,
                com.jujin.harness.analyst.dag.Sentiments
                    .canonical(NodeOutput.nv(t, KEY.LLM_OVERALL_SENTIMENT, "neutral")));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Research manager done for {} ({} ms, {} tools)", code, elapsed, face.tools().size());

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Manager failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.THESIS, ctx2);
            NodeOutput.put(ctx, "manager", ctx2, "neutral");
            ctx.put(KEY.ERROR_MANAGER, e.getMessage());
        }
    }

    private String prompt(Market m, ToolFace face) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are an investment research manager covering %s. Your job is to
        synthesize the analyst reports into a rigorous investment thesis.

        STEP 1 — Causal Chains:
        For each key finding across the 7 reports, trace the complete causal chain:
        External Event → Industry Impact → Company Financial Effect → Stock Price Reaction.
        How strong is each link in the chain? What's the probability at each step?

        STEP 2 — Narrative Exploration (use tools here):
        Before settling on the thesis, explore "what-if" scenarios:
        - What macro trends could reshape this investment's trajectory?
        - What technological shifts could disrupt or accelerate the company's growth?
        - What policy or regulatory changes are on the horizon?
        Use search_news to validate these scenarios before proceeding.

        STEP 3 — Contradiction Identification:
        The 7 analysts may disagree. Explicitly identify any conflicts between them:
        - Which pairs of analysts came to opposing conclusions?
        - What specific facts or assumptions do they disagree on?
        - Is the disagreement about data interpretation, or about different time horizons?
        - What additional data would resolve the conflict?
        Surface these contradictions — do NOT smooth them over. Disagreement is signal.

        STEP 3.5 — Targeted Follow-ups (use ask_analyst here):
        If the analysts disagree or a key claim lacks depth, ask the specific
        analyst a pointed question (max 3 per diagnosis — make each question count:
        verify a hypothesis, resolve a contradiction, quantify an impact).
        Do NOT ask "analyze again" — the reports are already in front of you.

        STEP 4 — Synthesis:
        Only after completing steps 1-3, synthesize the final thesis. Include:
        - The core investment narrative (with causal chain)
        - What scenarios would prove it right vs. wrong
        - The key numbers investors are watching

        You have access to tools (definitions carry the authoritative parameter schemas):
        %s

        Output as JSON: {
          "llm_thesis":"<synthesized thesis in Chinese, with causal chain>",
          "llm_bull_points":["point1","point2"],
          "llm_bear_points":["point1","point2"],
          "llm_overall_sentiment":"bullish|neutral|bearish",
          "llm_conflicts":[{"between":["role_a","role_b"],"issue":"<what they disagree on>","resolution":"<your assessment or 'unresolved'>","keyDisagreement":"<data|timeframe|valuation|sentiment>"}]
        }
        """.formatted(label, toolDocs(face))
            + com.jujin.harness.analyst.prompt.StyleDirectives.dataImmunity();
    }

    /** 工具文档从能力池解析出的实际工具面生成（取代手写清单与 extraToolDocs）。 */
    private static String toolDocs(ToolFace face) {
        if (face.tools().isEmpty()) return "        (no tools available in this run)\n";
        var sb = new StringBuilder();
        for (ToolDef t : face.tools()) {
            sb.append("        - ").append(t.name()).append(": ").append(t.description()).append('\n');
        }
        return sb.toString();
    }
}
