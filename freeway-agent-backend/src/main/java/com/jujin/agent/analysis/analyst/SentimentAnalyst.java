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

import java.util.Comparator;
import java.util.List;
import java.util.Set;

public final class SentimentAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(SentimentAnalyst.class);
    public static final String ROLE = "role_sentiment";
    public static final String LABEL = "情绪";
    private static final Set<DataCategory> CATS = Set.of(DataCategory.NEWS, DataCategory.SENTIMENT);

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final NewsClient newsClient;
    private final SearchRouter searchRouter;
    private String mySummary;
    private String mySentiment;

    public SentimentAnalyst(LlmClient fastLlm, DiagnosisMemory memory, NewsClient newsClient) {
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
        LOG.info("Sentiment analyst starting for {}@{}", code, market);
        emit.start("");

        var context = new StringBuilder();

        // 1. Quasi-official news (higher cred) → "正规媒体"
        var newsItems = ((List<DataItem>) ctx.getAs("cat-news"))
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();
        if (!newsItems.isEmpty()) {
            context.append("=== 正规媒体报道 (较高可信度) ===\n");
            for (var item : newsItems)
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(item.content()).append("\n\n");
        }

        // 2. Community posts (lower cred) → "社区舆论"
        var sentItems = (List<DataItem>) ctx.getAs("cat-sentiment");
        if (!sentItems.isEmpty()) {
            context.append("=== 社区帖子 (较低可信度，仅供参考情绪倾向) ===\n");
            for (var item : sentItems)
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(item.content()).append("\n\n");
        }

        // 3. Sentiment trend hint
        int newsCount = newsItems.size();
        int sentCount = sentItems.size();
        if (newsCount + sentCount > 0) {
            context.append("[分析提示：上面共有 ").append(newsCount)
                .append(" 条新闻 + ").append(sentCount)
                .append(" 条社区帖子。正规媒体和社区帖子的可信度不同，注意区分。"
                + "如果帖子中看多/看空比例明显，量化判断趋势方向。]\n");
        }

        // 4. Per-role memory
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
            this.mySummary = "情绪分析暂不可用(重试后仍失败)";
            emit.error("retry exhausted");
        }
        NodeOutput.put(ctx, this);
        LOG.info("Sentiment analyst done for {} ({} ms)", code, System.currentTimeMillis() - t0);
        emit.done();
    }

    private JsonObject runWithRetry(String name, String context, Market market) {
        try {
            String enriched = Tools.preSearch(searchRouter, "role_sentiment", name,
                "散户情绪 看多 看空 市场情绪",
                "股吧 雪球 热门讨论 舆情", market)
                + "\n\n" + context;
            return fastLlm.chatStructured(prompt(market), enriched);
        } catch (Exception e) {
            LOG.warn("Sentiment analysis failed: {}", e.getMessage());
            return null;
        }
    }

    private String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s sentiment analyst. Analyze the provided news articles below
        and assess public sentiment. Start from the shared news content. If the
        content lacks enough material for your analysis, use searchNews to find
        supplementary data -- but only if truly necessary.

        Consider:
        - Overall tone of news coverage (positive / negative / neutral)
        - Key themes (earnings, product launches, regulatory developments, M&A, etc.)
        - Market attention indicators (media coverage volume, headline prominence)
        - Any material events that could affect the stock price
                - Critically: is the current sentiment justified by substantive events,
                  or does it look like an overreaction? Extreme bearish sentiment without
                  material negative news is often a contrarian signal — especially when
                  the company's underlying business has not changed.

        Output as JSON: {"role":"role_sentiment","sentiment":"bullish|neutral|bearish",
        "summary":"<2-4 sentence analysis in Chinese>",
                "keyTopics":["topic1","topic2"],"newsCount":"<N>",
                "contrarianSignal":"过度悲观(机会区)|中性|过度乐观(风险区)",
                "sentimentSubstance":"有实质事件支撑|缺乏实质依据"}
        """.formatted(label);
    }
}
