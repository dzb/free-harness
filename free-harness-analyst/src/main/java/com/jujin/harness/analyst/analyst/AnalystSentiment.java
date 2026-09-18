package com.jujin.harness.analyst.analyst;

import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.prompt.MarketLabels;
import com.jujin.harness.analyst.prompt.SearchRouter;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.DataSpec;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.StockInfo;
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
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            identity != null ? anchor(identity, info) : anchor(name, code));

        List<DataItem> rawNews = fetch(dataSpecs().get(0));
        var newsItems = filterByCode(rawNews, code)
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();
        if (!newsItems.isEmpty()) {
            context.append("=== 正规媒体报道 (较高可信度) ===\n");
            for (var item : newsItems)
                context.append("[来源:").append(item.source())
                    .append(" cred:").append(item.credibility()).append("/10]\n")
                    .append(item.content()).append("\n\n");
        }

        List<DataItem> rawSent = fetch(dataSpecs().get(1));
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
    protected String domainPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s sentiment analyst. Analyze the provided news articles below
        and assess public sentiment. Start from the shared news content. If the
        content lacks enough material for your analysis, use searchNews to find
        supplementary data -- but only if truly necessary.

        必答 (每条须引用具体来源或数量):
        - 情绪方向: 正面/负面/中性, 说明依据的是哪几条内容
        - 情绪与事实的背离: 情绪强度是否有对应的实质事件支撑, 还是仅为情绪宣泄
        - 极端情绪判定: 若出现极端悲观却无实质利空 = 逆向机会区 (反之亦然)
        - 情绪拐点: 当前情绪处于升温、见顶还是退潮阶段, 依据是什么 (数量/措辞变化)
        - 一句话结论: 此刻跟随情绪走, 还是站在情绪对立面

        Output as JSON: {"llm_role":"role_sentiment","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<中文报告: 情绪方向、与事实的背离、极端情绪判定、情绪拐点>",
        "keyTopics":["topic1","topic2"],"newsCount":"<N>",
        "contrarianSignal":"过度悲观(机会区)|中性|过度乐观(风险区)",
        "sentimentSubstance":"有实质事件支撑|缺乏实质依据",
        "sentimentStage":"升温|见顶|退潮|平稳",
        "llm_falsifier":"<出现什么可观测的情绪/事件变化即证伪你的判断>"}
        """.formatted(label);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "情绪分析暂不可用"; }
}
