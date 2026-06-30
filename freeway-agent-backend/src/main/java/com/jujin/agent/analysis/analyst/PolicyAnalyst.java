package com.jujin.agent.analysis.analyst;


import com.jujin.agent.data.*;
import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.LlmClient.Tool;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.SearchRouter;
import com.jujin.agent.data.XueqiuClient;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.stream.Collectors;

public final class PolicyAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(PolicyAnalyst.class);
    public static final String ROLE = "role_policy";
    public static final String LABEL = "政策";
    private static final Set<DataCategory> CATS = Set.of(DataCategory.NEWS, DataCategory.CONTEXT);

    /** Policy-specific tools: general news + regulatory search. */
    private static final List<Tool> TOOLS = List.of(
        new Tool("searchNews", "Search general financial news.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query")),
                "required", List.of("query"))),
        new Tool("searchRegulation", "Search regulatory/policy announcements (证监会/国务院/发改委/央行).",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Policy search query in Chinese")),
                "required", List.of("query")))
    );

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final NewsClient newsClient;
    private final SearchRouter searchRouter;
    private String mySummary;
    private String mySentiment;

    public PolicyAnalyst(LlmClient fastLlm, DiagnosisMemory memory, NewsClient newsClient) {
        this.fastLlm = fastLlm;
        this.memory = memory;
        this.newsClient = newsClient;
        this.searchRouter = new SearchRouter(newsClient, new XueqiuClient());
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }
    @Override public String summary() { return mySummary; }
    @Override public String sentiment() { return mySentiment; }

    @Override
    @SuppressWarnings("unchecked")
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        String name = ctx.getAs(KEY.NAME);
        Market market = ctx.getAs(KEY.MARKET);
        NodeEmitter emit = new NodeEmitter(ROLE, ctx);
        LOG.info("Policy analyst starting for {}@{}", code, market);
        emit.start("");

        if (market != Market.CN) {
            this.mySentiment = "neutral";
            this.mySummary = "政策分析框架当前仅适用A股市场，" + market + "市场跳过";
            NodeOutput.put(ctx, this);
            emit.error("跳过");
            return;
        }

        var context = buildContext(ctx, code);
        JsonObject r = runWithRetry(name != null ? name : code, context, market);
        if (r != null) {
            this.mySentiment = NodeEmitter.nv(r, "sentiment", "neutral");
            this.mySummary = NodeEmitter.nv(r, "summary", "无分析");
        } else {
            this.mySentiment = "neutral";
            this.mySummary = "政策分析暂不可用(重试后仍失败)";
            emit.error("retry exhausted");
        }
        NodeOutput.put(ctx, this);
        LOG.info("Policy analyst done for {} ({} ms)", code, System.currentTimeMillis() - t0);
        emit.done();
    }

    @SuppressWarnings("unchecked")
    private String buildContext(FlowContext ctx, String code) {
        var newsItems = (List<DataItem>) ctx.getAs("cat-news");
        var ctxItems = (List<DataItem>) ctx.getAs("cat-context");
        var combined = new ArrayList<DataItem>();
        if (newsItems != null) combined.addAll(newsItems);
        if (ctxItems != null) combined.addAll(ctxItems);
        var context = combined.stream()
            .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
            .map(DataItem::toFormattedText)
            .collect(Collectors.joining("\n\n"));
        context += "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响。使用五层框架：宏观→监管→产业→地方→国际。"
            + "可使用searchRegulation专门搜索监管文件。]";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, ROLE);
            if (!hist.isBlank()) context = hist + "\n\n---\n\n" + context;
        }
        return context;
    }

    private JsonObject runWithRetry(String name, String context, Market market) {
        try {
            return fastLlm.chatStructured(prompt(market), context);
        } catch (Exception e) {
            LOG.warn("Policy analysis failed: {}", e.getMessage());
            return null;
        }
    }

    private String prompt(Market m) {
        return """
        You are an A-share policy analyst. Analyze the provided content through
        the policy lens. Start from shared news. If policy-specific details are
        sparse, call searchRegulation to find regulatory documents.

        Five-layer policy framework:
        1. Macro: monetary (RRR/interest rate/MLF/LPR), fiscal (bonds/tax), FX
        2. Regulatory: CSRC (IPO/refinancing/reduction/delisting), CBIRC, NDRC
        3. Industrial: State Council/ministry support or restriction
        4. Local: regional support (free trade zones, local industry funds)
        5. International: US-China relations, export controls, tariffs, sanctions

        Force grading: Guidance < Ministry Notice < State Council Document < Law.
        Time window: short-term (1-2w) / medium-term (1-3m) / long-term (6m+).

        Output as JSON: {"role":"role_policy","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>",
        "policyEvents":[{"event":"...","issuer":"...","date":"...","impact":"利好|利空|中性","strength":"强|中|弱"}],
        "industryDirection":"扶持|限制|中性",
        "overallRating":"重大利好|利好|中性|利空|重大利空",
        "timeWindow":"短期脉冲|中期趋势|长期结构性"}
        """;
    }
}
