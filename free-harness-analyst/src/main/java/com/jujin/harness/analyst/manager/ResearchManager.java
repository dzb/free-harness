package com.jujin.harness.analyst.manager;

import com.jujin.harness.analyst.analyst.Analyst;
import com.jujin.harness.analyst.AnalystRegistry;
import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.dag.NodeOutput;
import com.jujin.harness.analyst.LlmClient.Tool;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.prompt.MarketLabels;
import com.jujin.harness.data.client.FundFlowClient;
import com.jujin.harness.data.client.NewsClient;
import com.jujin.harness.data.Freshness;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.DataSpec;
import com.jujin.harness.data.store.DataSession;
import com.jujin.harness.data.store.LocalDataStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


public final class ResearchManager {

    private static final Logger LOG = LoggerFactory.getLogger(ResearchManager.class);
    private static final List<Tool> CORE_TOOLS = List.of(
        new Tool("searchNews", "Search financial news for specific topics.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query")),
                "required", List.of("query"))),
        new Tool("getFundFlow", "Get structured capital flow data (A-shares only).",
            Map.of("type", "object",
                "properties", Map.of(KEY.CODE, Map.of("type", "string", "description", "Stock code")),
                "required", List.of(KEY.CODE))),
        new Tool("deepenData", "Re-fetch data for a topic with stricter freshness. Use when an analyst report appears stale or when critical claims need the most current data. Topics: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS.",
            Map.of("type", "object",
                "properties", Map.of("topic", Map.of("type", "string", "description", "Data topic to deepen: FINANCIALS|NEWS|SENTIMENT|FUND_FLOW|SIGNALS")),
                "required", List.of("topic")))
    );

    /** web 工具在 enabled 时追加到工具面（经 WebToolsService 统一分发）。 */
    private final List<Tool> tools;
    private final com.jujin.harness.data.web.WebToolsService webTools;
    private final com.jujin.harness.data.mcp.McpToolsService mcpTools;

    private static List<Tool> mergeTools(List<Tool> core,
                                         com.jujin.harness.data.web.WebToolsService web,
                                         com.jujin.harness.data.mcp.McpToolsService mcp) {
        var merged = new ArrayList<Tool>(core);
        if (web != null && web.enabled()) {
            for (var t : web.tools())
                merged.add(new Tool(t.name(), t.description(), t.parameters()));
        }
        if (mcp != null && mcp.enabled()) {
            for (var t : mcp.tools())
                merged.add(new Tool(t.name(), t.description(), t.inputSchemaMap()));
        }
        return List.copyOf(merged);
    }

    private final LlmClient deepLlm;
    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final DiagnosisMemory memory;
    private final LocalDataStore store;

    @Inject
    public ResearchManager(@Inject("deep") LlmClient deepLlm, NewsClient newsClient,
                           FundFlowClient fundFlowClient, DiagnosisMemory memory,
                           LocalDataStore store, com.jujin.harness.data.web.WebToolsService webTools,
                           com.jujin.harness.data.mcp.McpToolsService mcpTools) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.memory = memory;
        this.store = store;
        this.webTools = webTools;
        this.mcpTools = mcpTools;
        this.tools = mergeTools(CORE_TOOLS, webTools, mcpTools);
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

        try {
            LlmClient.ToolExecutor executor = (toolName, args) -> {
                try {
                    if ("searchNews".equals(toolName)) {
                        var articles = newsClient.search(args.getString("query"), market);
                        return NewsClient.formatArticles(articles);
                    } else if ("getFundFlow".equals(toolName)) {
                        if (market != Market.CN) return "Fund flow data only available for A-shares";
                        var ff = fundFlowClient.fetch(code);
                        var nb = fundFlowClient.fetchNorthboundNet();
                        return FundFlowClient.format(ff, nb);
                    } else if ("deepenData".equals(toolName)) {
                        return runDeepenData(args.getString("topic"), code, market, session);
                    }
                } catch (Exception e) { /* best-effort, let LLM handle missing data */ }
                if (webTools != null && webTools.enabled()
                        && (com.jujin.harness.data.web.WebToolsService.TOOL_WEB_SEARCH.equals(toolName)
                            || com.jujin.harness.data.web.WebToolsService.TOOL_WEB_FETCH.equals(toolName))) {
                    try { return webTools.execute(toolName, args); }
                    catch (Exception e) { return "web 工具失败: " + e.getMessage(); }
                }
                if (mcpTools != null && mcpTools.enabled() && toolName.startsWith("mcp_")) {
                    return mcpTools.execute(toolName, args);
                }
                return "Unknown tool: " + toolName;
            };
            JsonObject t = deepLlm.chatWithTools(
                prompt(market), ctx2, tools, executor, 3);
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
            LOG.info("Research manager done for {} ({} ms)", code, elapsed);

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Manager failed for {} after {} ms: {}", code, elapsed, e.getMessage(), e);
            ctx.put(KEY.THESIS, ctx2);
            NodeOutput.put(ctx, "manager", ctx2, "neutral");
            ctx.put(KEY.ERROR_MANAGER, e.getMessage());
        }
    }

    private String prompt(Market m) {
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
        Use searchNews to validate these scenarios before proceeding.

        STEP 3 — Contradiction Identification:
        The 7 analysts may disagree. Explicitly identify any conflicts between them:
        - Which pairs of analysts came to opposing conclusions?
        - What specific facts or assumptions do they disagree on?
        - Is the disagreement about data interpretation, or about different time horizons?
        - What additional data would resolve the conflict?
        Surface these contradictions — do NOT smooth them over. Disagreement is signal.

        STEP 4 — Synthesis:
        Only after completing steps 1-3, synthesize the final thesis. Include:
        - The core investment narrative (with causal chain)
        - What scenarios would prove it right vs. wrong
        - The key numbers investors are watching

        You have access to tools:
        - searchNews(query): search financial news to validate scenarios and causal links
        - web_search(query): general web search (policy originals via site:csrc.gov.cn,
          announcements with after: date filter) — use to VERIFY claims that analyst
          reports cite without a source
        - web_fetch(url): fetch one page as text — read the source found by web_search
        - getFundFlow(code): get A-share capital flow data
        - deepenData(topic): re-fetch the latest data for a topic with stricter freshness.
          Use when an analyst report appears based on stale data, or when a critical
          claim needs verification with the most current data. Valid topics: FINANCIALS,
          NEWS, SENTIMENT, FUND_FLOW, SIGNALS.

        Output as JSON: {
          "llm_thesis":"<synthesized thesis in Chinese, with causal chain>",
          "llm_bull_points":["point1","point2"],
          "llm_bear_points":["point1","point2"],
          "llm_overall_sentiment":"bullish|neutral|bearish",
          "llm_conflicts":[{"between":["role_a","role_b"],"issue":"<what they disagree on>","resolution":"<your assessment or 'unresolved'>","keyDisagreement":"<data|timeframe|valuation|sentiment>"}]
        }
        """.formatted(label)
            + extraToolDocs()
            + com.jujin.harness.analyst.prompt.StyleDirectives.dataImmunity();
    }

    /** MCP 工具是运行时发现的，文档块只能动态拼（无任何 MCP 时返回空串，提示词不变）。 */
    private String extraToolDocs() {
        if (mcpTools == null || !mcpTools.enabled()) return "";
        var sb = new StringBuilder();
        for (Tool t : tools) {
            if (!t.name().startsWith("mcp_")) continue;
            sb.append("- ").append(t.name()).append(": ").append(t.description())
              .append(" (external MCP tool; parameters schema provided in the tool definition)\n");
        }
        if (sb.isEmpty()) return "";
        return "\n        Additional external tools (MCP servers):\n" + sb
            + "        Use these only when the built-in sources above cannot answer the question.\n";
    }

    /** Re-fetch data for a topic with stricter freshness via DataSession.extend(). */
    private String runDeepenData(String topicStr, String code, Market market, DataSession session) {
        try {
            DataTopic topic = DataTopic.valueOf(topicStr.toUpperCase());
            var child = session.extend();
            var spec = DataSpec.of(topic, DataSpec.Freshness.DAILY);  // stricter than normal
            var items = store.query(child, spec);
            if (items.isEmpty()) return "[deepenData] " + topicStr + ": 无新数据可用";
            return "[deepenData] " + topicStr + " (最新数据, " + items.size() + " 条):\n"
                + items.stream().map(DataItem::toFormattedText)
                    .collect(Collectors.joining("\n"));
        } catch (IllegalArgumentException e) {
            return "Unknown topic: " + topicStr + ". Valid: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS";
        }
    }
}
