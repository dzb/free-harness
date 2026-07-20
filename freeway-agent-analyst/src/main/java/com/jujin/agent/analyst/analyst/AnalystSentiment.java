package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.MarketLabels;
import com.jujin.agent.data.Market;
import com.jujin.agent.analyst.SearchRouter;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfo;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Comparator;
import java.util.List;

public final class AnalystSentiment extends AnalystPreSearch {

    public static final String ROLE = "role_sentiment";
    public static final String LABEL = "情绪";

    @Inject
    public AnalystSentiment(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.DAILY),
            DataSpec.of(DataTopic.SENTIMENT, DataSpec.Freshness.DAILY));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<LocalDataStore>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            identity != null ? anchor(identity, info) : anchor(name, code));

        List<DataItem> rawNews = (session != null && store != null)
            ? store.query(session, dataSpecs().get(0))
            : (List<DataItem>) ctx.getAs(KEY.CAT_NEWS);
        var newsItems = filterByCode(rawNews, code)
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();
        if (!newsItems.isEmpty()) {
            context.append("=== 正规媒体报道 (较高可信度) ===\n");
            for (var item : newsItems)
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(item.content()).append("\n\n");
        }

        List<DataItem> rawSent = (session != null && store != null)
            ? store.query(session, dataSpecs().get(1))
            : (List<DataItem>) ctx.getAs(KEY.CAT_SENTIMENT);
        var sentItems = filterByCode(rawSent, code);
        if (!sentItems.isEmpty()) {
            context.append("=== 社区帖子 (较低可信度，仅供参考情绪倾向) ===\n");
            for (var item : sentItems)
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(item.content()).append("\n\n");
        }

        int newsCount = newsItems.size(), sentCount = sentItems.size();
        if (newsCount + sentCount > 0) {
            context.append("[分析提示：上面共有 ").append(newsCount)
                .append(" 条新闻 + ").append(sentCount)
                .append(" 条社区帖子。正规媒体和社区帖子的可信度不同，注意区分。"
                + "如果帖子中看多/看空比例明显，量化判断趋势方向。]\n");
        }

        return context.toString();
    }

    @Override protected String preSearchQuery1() { return "散户情绪 看多 看空 市场情绪"; }
    @Override protected String preSearchQuery2() { return "股吧 雪球 热门讨论 舆情"; }

    @Override
    protected String prompt(Market m) {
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
                  material negative news is often a contrarian signal -- especially when
                  the company's underlying business has not changed.

        Output as JSON: {"llm_role":"role_sentiment","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<2-4 sentence analysis in Chinese>",
                "keyTopics":["topic1","topic2"],"newsCount":"<N>",
                "contrarianSignal":"过度悲观(机会区)|中性|过度乐观(风险区)",
                "sentimentSubstance":"有实质事件支撑|缺乏实质依据"}
        """.formatted(label);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "情绪分析暂不可用"; }
}
