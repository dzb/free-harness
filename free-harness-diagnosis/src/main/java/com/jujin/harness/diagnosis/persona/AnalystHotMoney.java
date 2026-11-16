package com.jujin.harness.diagnosis.persona;

import com.jujin.harness.diagnosis.dag.KEY;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.SearchRouter;
import com.jujin.harness.market.Freshness;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.DataSpec;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockInfo;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.*;

public final class AnalystHotMoney extends AnalystPreSearch {

    public static final String ROLE = "role_hot_money";
    public static final String LABEL = "游资";

    @Inject
    public AnalystHotMoney(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "游资/资金监控框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.FUND_FLOW, DataSpec.Freshness.INTRADAY),
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.DAILY),
            DataSpec.of(DataTopic.SIGNALS, DataSpec.Freshness.DAILY));
    }

    @Override
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            anchor(ctx, name, code));

        var flowItems = filterByCode(fetch(dataSpecs().get(0)), code);
        if (!flowItems.isEmpty()) {
            context.append("=== 资金流向 (结构化数据) ===\n");
            for (var item : flowItems)
                context.append(item.toFormattedText()).append("\n\n");
        }

        var newsItems = filterByCode(fetch(dataSpecs().get(1)), code);
        var ctxItems2 = filterByCode(fetch(dataSpecs().get(2)), code);
        var combined = new ArrayList<DataItem>();
        combined.addAll(newsItems);
        combined.addAll(ctxItems2);
        if (!combined.isEmpty()) {
            context.append("=== 新闻 ===\n");
            combined.stream()
                .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
                .forEach(item -> context.append("[")
                    .append(item.source()).append(" cred:").append(item.credibility()).append("/10] ")
                    .append(item.content()).append("\n\n"));
        }

        context.append("[你的任务：从资金面角度分析，关注主力资金、游资、北向资金动向。"
            + "追踪热点概念和板块轮动信号。]\n");

        return context.toString();
    }

    @Override protected String preSearchQuery1() { return "龙虎榜 北向资金 主力资金 游资 成交量"; }
    @Override protected String preSearchQuery2() { return "资金流向 板块轮动 主力净流入"; }

    @Override
    protected String domainPrompt(Market m) {
        return """
        You are a hot-money / capital flow analyst for A-shares.
        The provided data includes structured capital flow information
        and related news. Your analysis should focus on:
        - Major force (主力) vs retail flow direction and divergence
        - Dragon & Tiger board (龙虎榜) activity — are top-tier seats buying?
        - Northbound flow (北向) — net inflow/outflow trend and major stocks
        - Sector rotation signals — is money flowing into or out of this sector?
        - Hot concept tracking (热点概念) — what themes are attracting speculation?
        - Market microstructure: turnover rate, order book depth signals

        Search results for capital-flow queries are ALREADY included above
        ("定向搜索信息") — read them before concluding. If they are empty or
        off-topic, name the missing flow dimension and lower confidence.

        必答 (每条须给出资金规模或方向数值):
        - 主力资金方向与规模: 净流入/净流出金额或占比, 连续了几日
        - 谁在买: 龙虎榜席位性质 (机构/游资/北向) 及其买卖方向
        - 量价配合: 资金流向与价格变动是否一致; 背离时说明含义
        - 是否处于出货/吸筹阶段, 依据是什么
        - 结论: 资金面支持追入、观望还是离场

        Output as JSON: {"llm_role":"role_hot_money","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<中文报告: 主力方向规模、席位性质、量价配合、阶段判定>",
        "llm_summary":"<中文报告: 主力方向规模、席位性质、量价配合、阶段判定>","llm_digest":"<≤150字要点: 本维度结论 + 1-2 个最关键数字>",
        "mainForceSignal":"净流入|净流出|平衡|数据不足",
        "northboundSignal":"持续流入|持续流出|震荡|数据不足",
        "hotConcept":"<current hot sector/concept in Chinese, or '无明显热点'>",
        "sectorRotation":"资金流入|资金流出|横盘|无信号",
        "speculationIntensity":"高度活跃|适度活跃|低迷|无法判断",
        "capitalPhase":"吸筹|拉升|派发|观望|无法判断",
        "llm_falsifier":"<出现什么资金面变化即证伪你的判断>"}
        """;
    }

    @Override protected String failMessage() { return "游资分析暂不可用"; }
}
