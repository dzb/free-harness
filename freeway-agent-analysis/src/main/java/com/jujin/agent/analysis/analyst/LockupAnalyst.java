package com.jujin.agent.analysis.analyst;


import com.jujin.agent.data.*;
import com.jujin.agent.analysis.DiagnosisKeys;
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

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public final class LockupAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(LockupAnalyst.class);
    public static final String ROLE = "lockup";
    public static final String LABEL = "解禁";
    private static final Set<DataCategory> CATS = Set.of(DataCategory.NEWS);

    /** Lockup-specific tools: general news + lockup data search. */
    private static final List<Tool> TOOLS = List.of(
        new Tool("searchNews", "Search general financial news.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string", "description", "Search query")),
                "required", List.of("query"))),
        new Tool("checkLockup", "Search for lockup expiry and insider reduction events for this stock.",
            Map.of("type", "object",
                "properties", Map.of("query", Map.of("type", "string",
                    "description", "Search lockup/reduction events, e.g. '解禁' or '减持'")),
                "required", List.of("query")))
    );

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final NewsClient newsClient;
    private final SearchRouter searchRouter;

    public LockupAnalyst(LlmClient fastLlm, DiagnosisMemory memory, NewsClient newsClient) {
        this.fastLlm = fastLlm;
        this.memory = memory;
        this.newsClient = newsClient;
        this.searchRouter = new SearchRouter(newsClient, new XueqiuClient());
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override
    @SuppressWarnings("unchecked")
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        NodeEmitter emit = new NodeEmitter(ROLE, ctx);
        LOG.info("Lockup analyst starting for {}@{}", code, market);
        emit.start("");

        if (market != Market.CN) {
            ctx.put(DiagnosisKeys.analystSummary(ROLE), "解禁/减持监控框架当前仅适用A股市场，" + market + "市场跳过");
            ctx.put(DiagnosisKeys.analystSentiment(ROLE), "neutral");
            emit.error("跳过");
            return;
        }

        var context = buildContext(ctx, code);
        JsonObject r = runWithRetry(context, market);
        if (r != null) {
            ctx.put(DiagnosisKeys.analystSummary(ROLE), NodeEmitter.nv(r, "summary", "无分析"));
            ctx.put(DiagnosisKeys.analystSentiment(ROLE), NodeEmitter.nv(r, "sentiment", "neutral"));
            LOG.info("Lockup analyst done for {} ({} ms)", code, System.currentTimeMillis() - t0);
            emit.done();
        } else {
            ctx.put(DiagnosisKeys.analystSummary(ROLE), "解禁分析暂不可用(重试后仍失败)");
            ctx.put(DiagnosisKeys.analystSentiment(ROLE), "neutral");
            emit.error("retry exhausted");
        }
    }

    @SuppressWarnings("unchecked")
    private String buildContext(FlowContext ctx, String code) {
        var items = (List<DataItem>) ctx.getAs(DiagnosisKeys.categorizedData("NEWS"));
        var context = items != null ? items.stream()
            .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
            .map(DataItem::toFormattedText)
            .collect(Collectors.joining("\n\n")) : "";
        context += "\n\n[你的任务是关注解禁、减持、大股东动向相关风险。"
            + "可使用checkLockup工具专门搜索解禁/减持事件。]";
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, ROLE);
            if (!hist.isBlank()) context = hist + "\n\n---\n\n" + context;
        }
        return context;
    }

    private JsonObject runWithRetry(String context, Market market) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fastLlm.chatWithTools(prompt(market), context, TOOLS,
                    (toolName, args) -> Tools.execute(toolName, args, searchRouter, "LockupAnalyst", market), 2);
            } catch (Exception e) {
                if (attempt == 0) LOG.warn("Lockup retrying: {}", e.getMessage());
                else LOG.error("Lockup failed after retry", e);
            }
        }
        return null;
    }

    private String prompt(Market m) {
        return """
        You are an A-share lockup/reduction analyst. Start from shared content.
        If lockup/insider details are insufficient, use checkLockup to search.

        Framework:
        - Lockup types: IPO (1-3yr), private placement (6-18m), ESOP, strategic
        - Scale: unlock > 20%% free-float = significant; < 5%% = limited
        - Rules: 5%%+ shareholders max 1%%/90d via bidding, 2%% via block
        - Pre-disclosure: 15 trading days advance notice required
        - Motivation: premium over cost basis = stronger incentive

        Output as JSON: {"role":"lockup","sentiment":"bullish|neutral|bearish",
        "summary":"<2-4 sentence analysis in Chinese>",
        "insiderActivity":"增持|减持|无变动|数据缺失",
        "lockupEvents":[{"event":"...","date":"...","scale":"...","impact":"重大|中等|轻微"}],
        "reductionPressure":"重大压力|中等压力|轻微压力|无明显压力",
        "threeMonthRisk":"<assessment in Chinese>"}
        """;
    }
}
