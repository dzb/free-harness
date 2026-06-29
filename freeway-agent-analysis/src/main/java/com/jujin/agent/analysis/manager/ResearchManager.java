package com.jujin.agent.analysis.manager;

import com.jujin.agent.analysis.AnalystRegistry;
import com.jujin.agent.data.*;
import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.LlmClient.Tool;
import com.jujin.agent.analysis.MarketLabels;
import com.jujin.agent.analysis.analyst.AssumptionExtractor;
import com.jujin.agent.analysis.analyst.NodeEmitter;
import com.jujin.agent.data.FundFlowClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

public final class ResearchManager {

    private static final Logger LOG = LoggerFactory.getLogger(ResearchManager.class);
    private static final List<Tool> TOOLS = List.of(
        new Tool("searchNews", "Search financial news for specific topics.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query")),
                "required", List.of("query"))),
        new Tool("getFundFlow", "Get structured capital flow data (A-shares only).",
            Map.of("type", "object",
                "properties", Map.of(DiagnosisKeys.CODE, Map.of("type", "string", "description", "Stock code")),
                "required", List.of(DiagnosisKeys.CODE)))
    );

    private final LlmClient deepLlm;
    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final DiagnosisMemory memory;

    public ResearchManager(LlmClient deepLlm, NewsClient newsClient, FundFlowClient fundFlowClient,
                           DiagnosisMemory memory) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.memory = memory;
    }

    private static String buildSynthesisInput(FlowContext ctx) {
        Integer failures = ctx.getAs(DiagnosisKeys.QUALITY_FAILURES);
        var sb = new StringBuilder();
        if (failures != null && failures > 0)
            sb.append("⚠️ 数据质量: ").append(failures)
              .append(" 份分析师报告未通过质量检查, 请降低对应报告的权重\n\n");
        // Inject investment philosophy as system-level guidance
        String philCtx = ctx.<String>getAs("philosophyContext");
        if (philCtx != null && !philCtx.isBlank())
            sb.append(philCtx).append("\n\n");
        for (var a : AnalystRegistry.ALL) {
            sb.append(a.label()).append(":\n")
              .append(ctx.<String>getAs(DiagnosisKeys.analystSummary(a.role()))).append("\n\n");
        }
        // Include assumption extraction results
        String assumptionCtx = AssumptionExtractor.buildContext(ctx);
        if (!assumptionCtx.isBlank()) sb.append(assumptionCtx).append("\n");
        return sb.toString();
    }

    public void synthesize(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        NodeEmitter emit = new NodeEmitter("manager", ctx);
        LOG.info("Research manager synthesizing for {}@{}", code, market);
        emit.start("");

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
                    }
                } catch (Exception e) { /* best-effort, let LLM handle missing data */ }
                return "Unknown tool: " + toolName;
            };
            JsonObject t = deepLlm.chatWithTools(
                prompt(market), ctx2, TOOLS, executor, 3);
            String thesisText = NodeEmitter.nv(t, DiagnosisKeys.THESIS, ctx2);
            ctx.put(DiagnosisKeys.THESIS, thesisText);
            ctx.put(DiagnosisKeys.MANAGER_SENTIMENT, NodeEmitter.nv(t, "overallSentiment", "neutral"));
            ctx.put(DiagnosisKeys.MANAGER_SUMMARY, thesisText);
            // P3: causal chains
            ctx.put("causalChains", NodeEmitter.nv(t, "causalChains", "[]"));
            ctx.put("keyScenarios", NodeEmitter.nv(t, "keyScenarios", "[]"));
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("Research manager done for {} ({} ms)", code, elapsed);
            emit.done();
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            LOG.error("Manager failed for {} after {} ms: {}", code, elapsed, e.getMessage());
            ctx.put(DiagnosisKeys.THESIS, ctx2);
            emit.error(e.getMessage());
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

        STEP 3 — Synthesis:
        Only after completing steps 1-2, synthesize the final thesis. Include:
        - The core investment narrative (with causal chain)
        - What scenarios would prove it right vs. wrong
        - The key numbers investors are watching

        You have access to tools:
        - searchNews(query): search financial news to validate scenarios and causal links
        - getFundFlow(code): get A-share capital flow data

        Output as JSON: {
          "thesis":"<synthesized thesis in Chinese, with causal chain>",
          "causalChains":["<event> → <sector impact> → <financial effect> → <price implication>", ...],
          "keyScenarios":["<scenario description, probability, price impact>", ...],
          "bullPoints":["point1","point2"],
          "bearPoints":["point1","point2"],
          "overallSentiment":"bullish|neutral|bearish"
        }
        """.formatted(label);
    }
}
