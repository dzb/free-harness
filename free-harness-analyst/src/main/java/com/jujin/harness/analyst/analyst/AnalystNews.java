package com.jujin.harness.analyst.analyst;

import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.prompt.MarketLabels;
import com.jujin.harness.analyst.prompt.SearchRouter;
import com.jujin.harness.data.Freshness;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.DataSpec;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.StockInfo;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.*;


public final class AnalystNews extends AnalystPreSearch {

    public static final String ROLE = "role_news";
    public static final String LABEL = "新闻";

    @Inject
    public AnalystNews(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        List<DataItem> raw = fetch(dataSpecs().get(0));

        var context = new StringBuilder(
            identity != null ? anchor(identity, info) : anchor(name, code));
        var items = filterByCode(raw, code)
            .stream().sorted(Comparator.comparingInt(DataItem::credibility).reversed()).toList();
        var sourceHistogram = new LinkedHashMap<String, List<DataItem>>();
        for (var item : items)
            sourceHistogram.computeIfAbsent(item.source(), k -> new ArrayList<>()).add(item);

        context.append("=== 新闻来源分布 ===\n");
        for (var entry : sourceHistogram.entrySet())
            context.append("  ").append(entry.getKey()).append(": ").append(entry.getValue().size()).append("条\n");
        context.append("\n[ 可信度说明: ≥9 — 官方公告/权威财经, 7-8 — 主流媒体, 5-6 — 中小媒体/门户 ]\n\n");
        context.append("[ 你的任务是从新闻角度提炼关键事件，标注可信度，识别潜在催化剂。]\n\n");

        for (var item : items)
            context.append("[").append(item.timestamp()).append(" ")
                .append(item.source()).append(" cred:").append(item.credibility()).append("/10]\n")
                .append(item.content()).append("\n\n");

        return context.toString();
    }

    @Override protected String preSearchQuery1() { return "公告 业绩 财报 重大合同 事件驱动"; }
    @Override protected String preSearchQuery2() { return "行业新闻 公司动态 机构调研"; }

    @Override
    protected String domainPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        return """
        You are a %s news analyst. Analyze the provided news content and
        identify material events that could impact the stock price.

        必答 (每个事件须写出日期与来源):
        - 最具影响的单一事件: 哪个事件对股价的边际影响最大, 依据是什么
        - 事件与价格的关系: 消息是否已被price in (结合近期价格反应判断)
        - 交叉验证: 哪些事件被多个来源确认, 哪些仅单一来源 (后者可靠性打折)
        - 尚未被市场关注的信号: 有无被忽略但重要的事件
        - 结论: 消息面偏多/偏空/中性, 以及最该盯的下一个事件与时间

        Output as JSON: {"llm_role":"role_news","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<中文报告: 关键事件、是否已price in、交叉验证、被忽略的信号>",
        "keyEvents":[{"event":"...","source":"...","date":"...","impact":"利好|利空|中性",
          "credibility":"高|中|低"}],
        "mostImpactfulEvent":"<一句话>",
        "pricedIn":"已充分反映|部分反映|尚未反映",
        "catalystPotential":"强催化剂|温和催化剂|无催化剂",
        "llm_falsifier":"<出现什么消息面变化即证伪你的判断>"}
        """.formatted(label);
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "新闻分析暂不可用"; }
}
