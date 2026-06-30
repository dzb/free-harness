package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.MarketLabels;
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

public final class NewsAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(NewsAnalyst.class);
    public static final String ROLE = "role_news";
    public static final String LABEL = "新闻";
    private static final Set<DataCategory> CATS = Set.of(DataCategory.NEWS);

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final NewsClient newsClient;
    private final SearchRouter searchRouter;
    private String mySummary;
    private String mySentiment;

    public NewsAnalyst(LlmClient fastLlm, DiagnosisMemory memory, NewsClient newsClient) {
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
        LOG.info("News analyst starting for {}@{}", code, market);
        emit.start("");

        var context = new StringBuilder();

        // Sort by credibility descending, mark sources clearly
        var items = ((List<DataItem>) ctx.getAs("cat-news"))
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();

        // Group by source for dedup marking
        var sourceHistogram = new LinkedHashMap<String, List<DataItem>>();
        for (var item : items)
            sourceHistogram.computeIfAbsent(item.source(), k -> new ArrayList<>()).add(item);

        context.append("=== 财经新闻 (")
            .append(items.size()).append(" 条, ")
            .append(sourceHistogram.size()).append(" 个来源) ===\n");
        context.append("来源分布: ");
        sourceHistogram.forEach((src, list) ->
            context.append(src).append("(").append(list.size()).append("条) "));
        context.append("\n");
        // Credibility legend
        context.append("可信度说明: 8-10=权威/官方, 6-7=主流财经媒体, 4-5=聚合/社区, 1-3=低可信度\n\n");

        // List each item with credibility marker
        for (var item : items) {
            context.append("[")
                .append(item.source())
                .append(" | cred:").append(item.credibility()).append("/10")
                .append("]\n")
                .append(item.content()).append("\n\n");
        }

        context.append("[你的任务是分类新闻事件为利好/利空/中性，评估影响。"
            + "注意来源可信度差异——高cred来源的事件应给予更多权重。]\n");

        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, ROLE);
            if (!hist.isBlank())
                context.insert(0, hist + "\n\n---\n\n");
        }

        String ctxStr = context.toString();
        JsonObject r = runWithRetry(name != null ? name : code, ctxStr, market);
        if (r != null) {
            this.mySentiment = NodeEmitter.nv(r, "sentiment", "neutral");
            this.mySummary = NodeEmitter.nv(r, "summary", "无分析");
        } else {
            this.mySentiment = "neutral";
            this.mySummary = "新闻分析暂不可用(重试后仍失败)";
            emit.error("retry exhausted");
        }
        NodeOutput.put(ctx, this);
        LOG.info("News analyst done for {} ({} ms)", code, System.currentTimeMillis() - t0);
        emit.done();
    }

    private JsonObject runWithRetry(String name, String context, Market market) {
        try {
            String enriched = Tools.preSearch(searchRouter, "role_news", name,
                "公告 业绩 财报 重大合同 事件驱动",
                "行业新闻 公司动态 机构调研", market)
                + "\n\n" + context;
            return fastLlm.chatStructured(prompt(market), enriched);
        } catch (Exception e) {
            LOG.warn("News analysis failed: {}", e.getMessage());
            return null;
        }
    }

    private String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s news analyst. Analyze the provided news and classify
        major items as positive/negative/neutral. Start from the shared content.
        Call searchNews only if your area lacks sufficient detail.

        Framework:
        - Source credibility: weigh higher-cred sources more heavily
        - Sector context: watch for sector-level catalysts and linkages
        - Event-driven signals: earnings pre-announcements, major contracts, research visits

        Output as JSON: {"role":"role_news","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>",
        "positiveCount":"<N>","negativeCount":"<N>","neutralCount":"<N>",
        "keyEvents":["event1|date|impact","event2|date|impact"],
        "riskEvents":["risk1","risk2"]}
        """.formatted(label);
    }
}
