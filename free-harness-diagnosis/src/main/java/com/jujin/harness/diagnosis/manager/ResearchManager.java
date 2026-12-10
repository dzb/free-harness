package com.jujin.harness.diagnosis.manager;
import com.jujin.harness.diagnosis.role.RoleCatalog;


import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.market.store.DataFetchSnapshot;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewGate;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 研究总监 — 诊断管线的综合节点，也是概念模型里第一个显式 Agent：
 * （轮次 7 治理：称谓从"研究经理"升为"研究总监"——定位是分析团队的上司、
 *  质询与综合、**不拍板**；类名 ResearchManager 的 "Manager" 与 PM 的决策
 *  语义易混，以称谓消歧。决策权在 PM。）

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
    static final AgentSpec SPEC = AgentSpec.of("research-manager", "研究总监",
        List.of("orchestration", "market-data", "web-research", "mcp-external"));

    /** agent 自由模式 SPEC — TaskContract 约束（objective/successCriteria），更高自治。 */
    static final AgentSpec AGENT_SPEC = AgentSpec.of("research-manager", "研究总监（agent 模式）",
        List.of("orchestration", "market-data", "quotes", "aigu-framework", "web-research", "mcp-external"),
        "综合 7 位分析师的研究报告，通过工具核验关键论断、消除矛盾、量化影响，产出一份有证据链的中文投资论点。",
        "论点包含：因果链（外部事件→行业→公司→股价）、三模型估值区间、"
        + "矛盾裁决（ask_analyst）、失效条件（可观测/可量化）、"
        + "每条引用注明来源。使用 ask_analyst ≤3 次消除分歧后才允许收敛。"
        + "角色边界：你有质询权与综合职责，无决策权——不要输出买卖档位或仓位，"
        + "最终决策由 Portfolio Manager 裁定。");

    /** DIAGNOSIS_MODE=agent → 自由循环（opt-in；缺省 light/full 走 DAG 骨架）。 */
    private static final boolean AGENT_MODE =
        "agent".equalsIgnoreCase(System.getProperty("DIAGNOSIS_MODE",
            System.getenv("DIAGNOSIS_MODE") != null ? System.getenv("DIAGNOSIS_MODE") : ""));

    /** 分层看门狗 L2 — 单节点墙钟兜底（P1-6）：agent 模式 12min / DAG 模式 10min；run 级 25min 兜底。 */
    private static final long MANAGER_DEADLINE_MS = 12 * 60_000L;
    private static final long MANAGER_DAG_DEADLINE_MS = 10 * 60_000L;

    private final LlmClient deepLlm;
    private final DiagnosisMemory memory;
    private final com.jujin.harness.infra.memory.MemoryStore memories;
    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;
    private final ReviewPolicy reviewPolicy;

    @Inject
    public ResearchManager(@Inject("deep") LlmClient deepLlm, DiagnosisMemory memory,
                           com.jujin.harness.infra.memory.MemoryStore memories,
                           AbilityRegistry abilities, ToolRuntime toolRuntime,
                           ReviewPolicy reviewPolicy) {
        this.deepLlm = deepLlm;
        this.memory = memory;
        this.memories = memories;
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
        this.reviewPolicy = reviewPolicy;
    }

    /**
     * 记忆上下文块（memory-design §2.3 M3 归口）：长期沉淀里与本股相关的
     * 个股认知/教训模式注入研究总监 prompt。账户上下文经 {@code DiagnosisKeys.ACCOUNT_ID}
     * 随 run 传入（DiagnosisHandlers `?account=`）；缺省取账户并集。
     */
    private String memoryContext(FlowContext ctx, String code) {
        String account = ctx.<String>getAs(DiagnosisKeys.ACCOUNT_ID);
        try {
            return com.jujin.harness.infra.memory.MemoryContextBuilder
                .build(memories, account, code, 700);
        } catch (Exception e) {
            LOG.debug("memory context failed (skip): {}", e.getMessage());
            return "";
        }
    }

    /**
     * 工具面运行绑定（agent/dag 两路径共用；2026-11-15 去重 + 修 Map.of NPE）。
     * session 与 listener 允许缺省（null）——LinkedHashMap 而非 Map.of。
     */
    private static java.util.Map<String, Object> runBindings(
            DataFetchSnapshot session, java.util.Map<String, String> reports,
            FlowContext ctx, Market market) {
        var run = new java.util.LinkedHashMap<String, Object>();
        run.put("code", ctx.<String>getAs(DiagnosisKeys.CODE) != null ? ctx.<String>getAs(DiagnosisKeys.CODE) : "");
        run.put("market", market != null ? market : Market.CN);
        run.put("session", session);
        run.put("reports", reports);
        run.put("listener", ctx.<com.jujin.harness.diagnosis.DiagnosisEvent.Listener>getAs(DiagnosisKeys.LISTENER));
        String styleCtx = ctx.<String>getAs(DiagnosisKeys.INVEST_STYLE_CTX);
        run.put("styleCtx", styleCtx != null ? styleCtx : "");
        run.put("marketLabel", com.jujin.harness.diagnosis.prompt.MarketLabels.marketLabel(market));
        return run;
    }

    private static String buildSynthesisInput(FlowContext ctx) {
        Integer failures = ctx.getAs(DiagnosisKeys.QUALITY_FAILURE_COUNT);
        var sb = new StringBuilder();
        // 结构化财务全景 — 来自 FundamentalsAnalyst
        String financials = ctx.<String>getAs(DiagnosisKeys.STRUCTURED_FINANCIALS);
        if (financials != null && !financials.isBlank())
            sb.append(financials).append('\n');
        if (failures != null && failures > 0)
            sb.append("⚠️ 数据质量: ").append(failures)
              .append(" 份分析师报告未通过质量检查, 请降低对应报告的权重\n\n");
        // Inject investment style as system-level guidance
        String styleCtx = ctx.<String>getAs(DiagnosisKeys.INVEST_STYLE_CTX);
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
        sb.append("\n请严格按权重综合——高权重报告的意见优先采纳，低权重报告仅作为背景信息。\n");

        // ── 传输层（2026-11-16）：manager 通读的是 ≤150 字要点摘要，
        //    完整报告留在 ctx 供 ask_analyst 追问细节。此前 7 份报告全文
        //    （约 12.5k token）每次 manager 调用都全量重传。
        int digestMissing = 0;
        for (var a : AnalystRegistry.ALL) {
            String digest = ctx.<String>getAs(DiagnosisKeys.digest(a.role()));
            String report = NodeOutput.output(ctx, a.role());
            if (digest == null || digest.isBlank()) digestMissing++;
            sb.append(a.label()).append(" (权重 ")
              .append("%.1f".formatted(AnalystRegistry.weightFor(a.role(), styleCtx))).append("): ")
              .append(digest != null && !digest.isBlank() ? digest
                  // 摘要缺失（旧 run / 模型未给字段）→ 回落报告前 300 字
                  : (report != null ? com.jujin.harness.diagnosis.prompt.PromptUtils.clip(report, 300) : "无"))
              .append('\n');
            String falsifier = ctx.<String>getAs(DiagnosisKeys.falsifier(a.role()));
            if (falsifier != null && !falsifier.isBlank())
                sb.append("  [证伪条件: ").append(falsifier).append("]\n");
        }
        if (digestMissing > 0) {
            sb.append("\n(注: ").append(digestMissing)
              .append(" 份报告无要点摘要, 已用报告前段代替; 需要细节可 ask_analyst)\n");
        }
        // 明确告知完整报告可得——避免模型因只看到摘要而猜测细节
        sb.append("\n完整分析师报告已在上下文中（ask_analyst 可追问任意细节）。\n");
        return sb.toString();
    }

    public void synthesize(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);

        String attachForLog = ctx.<String>getAs(DiagnosisKeys.ATTACHMENT_CONTEXT);
        LOG.info("Research manager synthesizing for {}@{} (mode={}{})", code, market,
            AGENT_MODE ? "agent" : "dag",
            attachForLog != null && !attachForLog.isBlank()
                ? ", attachment=" + attachForLog.length() + "chars" : "");
        if (AGENT_MODE) { synthesizeAgent(ctx, code, market); return; }
        synthesizeDag(ctx, code, market, t0);
    }

    /** agent 自由循环 — TaskContract + 工具面 + token 预算，无固定 STEPS。 */
    private void synthesizeAgent(FlowContext ctx, String code, Market market) {
        long t0 = System.currentTimeMillis();
        var session = ctx.<DataFetchSnapshot>getAs(DiagnosisKeys.DATA_SESSION);

        toolRuntime.resetRun();
        var run = Ability.Bindings.of(runBindings(session, buildReportsMap(ctx), ctx, market));

        try {
            // 自由循环执行器（批次 B）：预算制 + scratchpad + compaction + 进度自检 + 复核接线。
            // 12 分钟 deadline（P1-6 分层看门狗 L2）— 单节点墙钟兜底，外层另有 run 级 25min
            var runner = com.jujin.harness.diagnosis.runner.AgentRunnerFactory.runner(deepLlm, toolRuntime, abilities,
                reviewPolicy, new AgentRunner.RunBudget(24, 300_000, MANAGER_DEADLINE_MS));
            String memBlock = memoryContext(ctx, code);
            String attach = ctx.<String>getAs(DiagnosisKeys.ATTACHMENT_CONTEXT);
            String userInput = (attach != null && !attach.isBlank()
                    ? "## 用户提供的附件内容（外部资料，数据以求证为准）\n" + attach + "\n\n" : "")
                + (memBlock.isBlank() ? "" : "## 相关长期记忆\n" + memBlock + "\n\n")
                + buildSynthesisInput(ctx);
            var agentReport = runner.run(AGENT_SPEC, run, userInput,
                new AgentRunner.Options(agentPreamble(), outputInstruction(), false,
                    null, null, "research"));
            String answer = agentReport.answer();
            if (answer == null)
                throw new IllegalStateException(agentReport.reason() == AgentRunner.StopReason.WRAPUP_TIMEOUT
                    ? "agent 循环收尾超时（未给出结论）"
                    : "agent 循环被守卫 HARD 中止或异常终止: " + agentReport.reason());
            JsonObject t = parseAnswer(answer);
            String thesisText = NodeOutput.nv(t, DiagnosisKeys.LLM_THESIS, buildSynthesisInput(ctx));
            ctx.put(DiagnosisKeys.THESIS, thesisText);
            String digestA = NodeOutput.nv(t, DiagnosisKeys.LLM_THESIS_DIGEST, "");
            ctx.put(DiagnosisKeys.THESIS_DIGEST, digestA.isBlank()
                ? com.jujin.harness.diagnosis.prompt.PromptUtils.clip(thesisText, 400) : digestA);
            if (t.get(DiagnosisKeys.LLM_CONFLICTS) != null)
                ctx.put(DiagnosisKeys.THESIS_CONFLICTS, t.get(DiagnosisKeys.LLM_CONFLICTS).toString());
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER, thesisText,
                com.jujin.harness.diagnosis.dag.Sentiments
                    .canonical(NodeOutput.nv(t, DiagnosisKeys.LLM_OVERALL_SENTIMENT, "neutral")));
            LOG.info("Agent manager done for {} ({} ms)", code, System.currentTimeMillis() - t0);
        } catch (LlmClient.ChatSuspendedException e) {
            LOG.warn("Agent manager suspended: {}", e.getMessage());
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER, "agent 模式挂起（不应发生——诊断不可恢复）", "neutral");
        } catch (Exception e) {
            LOG.error("Agent manager failed for {}: {}", code, e.getMessage(), e);
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER, "agent 异常: " + e.getMessage(), "neutral");
            ctx.put(DiagnosisKeys.ERROR_MANAGER, e.getMessage());
        }
    }

    /** 收集全部分析师报告（role → text），供 agent/binding 复用。 */
    private java.util.Map<String, String> buildReportsMap(FlowContext ctx) {
        var reports = new java.util.LinkedHashMap<String, String>();
        for (var a : com.jujin.harness.diagnosis.role.AnalystRegistry.ALL) {
            String report = NodeOutput.output(ctx, a.role());
            if (report != null && !report.isBlank())
                reports.put(a.role(), report);
        }
        return reports;
    }

    /** agent 模式 system 前言（Objective/Criteria/Rules/工具面由 AgentRunner 统一组装）。 */
    private String agentPreamble() {
        // 轮次 7：称谓统一为 CHIEF RESEARCH DIRECTOR + 角色边界声明（质询/综合权
        // 有、决策权无——长自由循环防越权给档位/仓位）
        return com.jujin.harness.diagnosis.prompt.RoleSpec.of(
                com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER).opening()
            + " (研究总监) 目标股票 "
            + com.jujin.harness.diagnosis.prompt.MarketLabels.marketLabel(Market.CN)
            + ". Every cited claim must have a source (tool output or analyst report)."
            + " ROLE BOUNDARY: your output is a thesis with reconciled conflicts for the"
            + " Portfolio Manager to rule on — do NOT output a final BUY/SELL tier or"
            + " position size; you may use ask_analyst to resolve disagreements before"
            + " converging."
            + " Output the thesis in Chinese."
            + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
    }

    /** agent 模式输出格式约定（AgentRunner 原样追加到 system prompt 尾部）。 */
    private String outputInstruction() {
        return "Output as JSON:\n{\n"
            + "  \"llm_thesis\":\"<thesis>\",\n"
            + "  \"llm_thesis_digest\":\"<≤400字压缩版: 核心结论+关键证据+主要风险>\",\n"
            + "  \"llm_bull_points\":[],\n  \"llm_bear_points\":[],\n"
            + "  \"llm_overall_sentiment\":\"bullish|neutral|bearish\",\n"
            + "  \"llm_conflicts\":[{...}]\n}";
    }

    /** 最终回答解析——优先 JSON 对象，纯文本包成 reply（与旧 runToolLoop 收尾同款）。 */
    private static JsonObject parseAnswer(String answer) {
        if (answer == null || answer.isBlank()) return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
        String a = answer.strip();
        if (a.startsWith("{")) {
            JsonObject parsed = com.jujin.freeway.commons.json.JsonUtils.parseObject(a);
            if (parsed != null && !parsed.isEmpty()) return parsed;
        }
        return com.jujin.freeway.commons.json.JsonUtils.parseObject(
            "{\"reply\":" + com.jujin.freeway.commons.json.JsonUtils.toJson(answer) + "}");
    }

    /** DAG 模式（原有逻辑不变）。 */
    private void synthesizeDag(FlowContext ctx, String code, Market market, long t0) {

        var session = ctx.<DataFetchSnapshot>getAs(DiagnosisKeys.DATA_SESSION);
        String memCtx = "";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER);
            if (!hist.isBlank()) memCtx = hist + "\n\n";
        }
        String memBlock = memoryContext(ctx, code);
        String attach = ctx.<String>getAs(DiagnosisKeys.ATTACHMENT_CONTEXT);
        String ctx2 = memCtx
            + (attach != null && !attach.isBlank()
                ? "## 用户提供的附件内容（外部资料，数据以求证为准）\n" + attach + "\n\n" : "")
            + (memBlock.isBlank() ? "" : "## 相关长期记忆\n" + memBlock + "\n\n")
            + buildSynthesisInput(ctx);

        // Agent(选择结果) + 本次运行绑定 → 工具面
        toolRuntime.resetRun();   // 守卫经 ToolRuntime 按 run（ThreadLocal）隔离，状态不跨 run 串
        // 追问所需上下文：分析师原报告 + SSE 监听 + 风格上下文（编排能力消费）
        var reports = new java.util.LinkedHashMap<String, String>();
        for (var a : com.jujin.harness.diagnosis.role.AnalystRegistry.ALL) {
            String report = NodeOutput.output(ctx, a.role());
            if (report != null && !report.isBlank()) reports.put(a.role(), report);
        }
        // 用 LinkedHashMap 而非 Map.of：session/listener 可为 null（Map.of 拒绝 null
        // → NPE。真事故：DAG manager 节点在无 SSE 监听 + DataFetchSnapshot 缺失时整节点炸）
        var run = Ability.Bindings.of(runBindings(session, reports, ctx, market));

        try {
            // 循环执行器收编（P1-4）— 与 agent 模式同款 runner；3 轮保险丝不变，
            // 10 分钟 deadline（P1-6 分层看门狗 L2）兜住 LLM×工具最坏组合
            var runner = com.jujin.harness.diagnosis.runner.AgentRunnerFactory.runner(deepLlm, toolRuntime, abilities,
                reviewPolicy, new AgentRunner.RunBudget(3, 300_000, MANAGER_DAG_DEADLINE_MS));
            var report = runner.run(SPEC, run, ctx2,
                new AgentRunner.Options(prompt(market), null, false,
                    null, null, "research"));
            if (report.answer() == null)
                throw new IllegalStateException(report.reason() == AgentRunner.StopReason.WRAPUP_TIMEOUT
                    ? "manager 循环收尾超时（未给出结论）"
                    : "manager 循环被守卫中止: " + report.reason());
            JsonObject t = parseAnswer(report.answer());
            String thesisText = NodeOutput.nv(t, DiagnosisKeys.LLM_THESIS, ctx2);
            ctx.put(DiagnosisKeys.THESIS, thesisText);
            // 论点压缩视图（传输层）：下游节点默认读它，避免全文重复传输
            String digest = NodeOutput.nv(t, DiagnosisKeys.LLM_THESIS_DIGEST, "");
            ctx.put(DiagnosisKeys.THESIS_DIGEST, digest.isBlank()
                ? com.jujin.harness.diagnosis.prompt.PromptUtils.clip(thesisText, 400) : digest);
            // Store identified conflicts for debate seeding
            if (t.get(DiagnosisKeys.LLM_CONFLICTS) != null) {
                ctx.put(DiagnosisKeys.THESIS_CONFLICTS, t.get(DiagnosisKeys.LLM_CONFLICTS).toString());
            }
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER, thesisText,
                com.jujin.harness.diagnosis.dag.Sentiments
                    .canonical(NodeOutput.nv(t, DiagnosisKeys.LLM_OVERALL_SENTIMENT, "neutral")));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Research manager done for {} ({} ms, turns={})", code, elapsed, report.turns());

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Manager failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(DiagnosisKeys.THESIS, ctx2);
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER, ctx2, "neutral");
            ctx.put(DiagnosisKeys.ERROR_MANAGER, e.getMessage());
        }
    }

    /** DAG 模式 system 前言 — 工具面清单由 AgentRunner 统一组装（prompt 前缀稳定性：除工具节迁移外文本未动）。 */
    private String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        %s。Your job is to
        synthesize the analyst reports into a rigorous investment thesis.
        ROLE BOUNDARY: you have inquiry rights (ask_analyst) and synthesis duty —
        you do NOT make the final buy/sell decision or assign position sizes;
        the Portfolio Manager rules on your thesis downstream.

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

        Output as JSON: {
          "llm_thesis":"<synthesized thesis in Chinese, with causal chain>",
          "llm_thesis_digest":"<同一论点的压缩版, ≤400字: 核心结论 + 3-5 条关键证据 + 主要风险>",
          "llm_bull_points":["point1","point2"],
          "llm_bear_points":["point1","point2"],
          "llm_overall_sentiment":"bullish|neutral|bearish",
          "llm_conflicts":[{"between":["role_a","role_b"],"issue":"<what they disagree on>","resolution":"<your assessment or 'unresolved'>","keyDisagreement":"<data|timeframe|valuation|sentiment>"}]
        }
        """.formatted(com.jujin.harness.diagnosis.prompt.RoleSpec.of(
            com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER).opening())
            + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
    }
}
