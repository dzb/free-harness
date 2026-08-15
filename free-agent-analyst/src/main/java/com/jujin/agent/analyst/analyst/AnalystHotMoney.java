package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.dag.KEY;
import com.jujin.agent.analyst.memory.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.analyst.prompt.SearchRouter;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.*;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystPreSearch;
import com.jujin.agent.data.Freshness;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfo;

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
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<LocalDataStore>getAs(KEY.DATA_STORE);
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var context = new StringBuilder(
            identity != null ? anchor(identity, info) : anchor(name, code));

        var flowItems = filterByCode(
            (session != null && store != null)
                ? store.query(session, dataSpecs().get(0))
                : (List<DataItem>) ctx.getAs(KEY.CAT_FLOW), code);
        if (!flowItems.isEmpty()) {
            context.append("=== 资金流向 (结构化数据) ===\n");
            for (var item : flowItems)
                context.append(item.toFormattedText()).append("\n\n");
        }

        var newsItems = filterByCode(
            (session != null && store != null)
                ? store.query(session, dataSpecs().get(1))
                : (List<DataItem>) ctx.getAs(KEY.CAT_NEWS), code);
        var ctxItems2 = filterByCode(
            (session != null && store != null)
                ? store.query(session, dataSpecs().get(2))
                : (List<DataItem>) ctx.getAs(KEY.CAT_CONTEXT), code);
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
    protected String prompt(Market m) {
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

        If the structured data is insufficient, use searchNews to find
        supplementary capital flow reports and sentiment.

        Output as JSON: {"llm_role":"role_hot_money","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<3-5 sentence analysis in Chinese>",
        "mainForceSignal":"净流入|净流出|平衡|数据不足",
        "northboundSignal":"持续流入|持续流出|震荡|数据不足",
        "hotConcept":"<current hot sector/concept in Chinese, or '无明显热点'>",
        "sectorRotation":"资金流入|资金流出|横盘|无信号",
        "speculationIntensity":"高度活跃|适度活跃|低迷|无法判断"}
        """;
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "游资分析暂不可用"; }
}
