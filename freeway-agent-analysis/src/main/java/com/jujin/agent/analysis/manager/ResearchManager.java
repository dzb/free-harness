package com.jujin.agent.analysis.manager;

import com.jujin.agent.analysis.AnalystRegistry;
import com.jujin.agent.data.*;
import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.LlmClient.Tool;
import com.jujin.agent.analysis.MarketLabels;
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
        for (var a : AnalystRegistry.ALL) {
            sb.append(a.label()).append(":\n")
              .append(ctx.<String>getAs(DiagnosisKeys.analystSummary(a.role()))).append("\n\n");
        }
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
        You are an investment research manager covering %s. Review the analyst
        reports below and synthesize them into a single investment thesis.

        You have access to tools to fill information gaps:
        - searchNews(query): search financial news for specific topics when reports
          mention something that needs deeper investigation
        - getFundFlow(code): get structured capital flow data (A-shares) when the
          hot money report lacks quantitative details

        Use tools when: analysts disagree on a key point, a report mentions a topic
        without specifics, or quantitative data is missing. After gathering additional
        context, synthesize a final thesis.

        Highlight agreements and disagreements between analysts. Your final output
        must be valid JSON.

        Output as JSON: {"thesis":"<synthesized thesis in Chinese>",
        "bullPoints":["point1","point2"],"bearPoints":["point1","point2"],
        "overallSentiment":"bullish|neutral|bearish"}
        """.formatted(label);
    }
}
