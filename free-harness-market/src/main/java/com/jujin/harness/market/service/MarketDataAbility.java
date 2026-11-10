package com.jujin.harness.market.service;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.Freshness;
import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.client.FundFlowClient;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.spi.DataSpec;
import com.jujin.harness.market.store.DataSession;
import com.jujin.harness.market.store.LocalDataStore;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 行情数据能力 — 原驻 ResearchManager.CORE_TOOLS 的三个研究工具迁入能力池
 * （依赖 NewsClient/FundFlowClient/LocalDataStore/DataSession 全在 data 模块）。
 *
 * <p>运行绑定（{@link Bindings}）：
 * <ul>
 *   <li>{@code code} — 股票代码（get_fund_flow/deepen_data 必需）</li>
 *   <li>{@code market} — {@link Market}</li>
 *   <li>{@code session} — {@link DataSession}（deepen_data 的按需补数）</li>
 * </ul>
 * 缺绑定的工具从面里剔除（如无 code 时不露 get_fund_flow——LLM 看不见就不会调）。
 */
public final class MarketDataAbility implements Ability {

    private final NewsClient newsClient;
    private final FundFlowClient fundFlowClient;
    private final LocalDataStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public MarketDataAbility(NewsClient newsClient, FundFlowClient fundFlowClient,
                             LocalDataStore store) {
        this.newsClient = newsClient;
        this.fundFlowClient = fundFlowClient;
        this.store = store;
    }

    @Override public String id() { return "market-data"; }

    @Override public String title() { return "行情与基本面数据"; }

    @Override public String whenToUse() {
        return "内置行情/基本面数据源：搜索财经新闻验证场景与因果链、获取 A 股资金流、"
            + "以更严格的新鲜度补拉某类数据（分析师报告疑似过时或关键论断需要最新数据时）。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String code = run.get("code", String.class);
        Market market = run.get("market", Market.class);
        DataSession session = run.get("session", DataSession.class);

        var out = new java.util.ArrayList<ToolDef>();
        out.add(ToolDef.builder("search_news")
            .description("Search financial news for specific topics.")
            .param("query", "Search query")
            .readOnly()
            .executor(args -> {
                var articles = newsClient.search(args.getString("query"),
                    market != null ? market : Market.CN);
                return NewsClient.formatArticles(articles);
            })
            .build());
        if (code != null && !code.isBlank()) {
            out.add(ToolDef.builder("get_fund_flow")
                .description("Get structured capital flow data (A-shares only).")
                .readOnly()
                .executor(args -> {
                    if (market != Market.CN) return "Fund flow data only available for A-shares";
                    var ff = fundFlowClient.fetch(code);
                    var nb = fundFlowClient.fetchNorthboundNet();
                    return FundFlowClient.format(ff, nb);
                })
                .build());
        }
        if (session != null) {
            out.add(ToolDef.builder("deepen_data")
                .description("Re-fetch data for a topic with stricter freshness. Use when an "
                    + "analyst report appears stale or when critical claims need the most current "
                    + "data. Topics: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS.")
                .param("topic", "Data topic to deepen: FINANCIALS|NEWS|SENTIMENT|FUND_FLOW|SIGNALS")
                .readOnly()
                .executor(args -> runDeepenData(args.getString("topic"), session))
                .build());
        }
        return List.copyOf(out);
    }

    /** 原 ResearchManager.runDeepenData — 按需以 DAILY 新鲜度补拉某类数据。 */
    private String runDeepenData(String topicStr, DataSession session) {
        try {
            DataTopic topic = DataTopic.valueOf(topicStr.toUpperCase());
            var child = session.extend();
            var spec = DataSpec.of(topic, DataSpec.Freshness.DAILY);  // stricter than normal
            var items = store.query(child, spec);
            if (items.isEmpty()) return "[deepen_data] " + topicStr + ": 无新数据可用";
            return "[deepen_data] " + topicStr + " (最新数据, " + items.size() + " 条):\n"
                + items.stream().map(DataItem::toFormattedText)
                    .collect(Collectors.joining("\n"));
        } catch (IllegalArgumentException e) {
            return "Unknown topic: " + topicStr + ". Valid: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS";
        }
    }
}
