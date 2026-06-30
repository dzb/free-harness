package com.jujin.agent.analysis.analyst;


import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

public final class HotMoneyAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(HotMoneyAnalyst.class);
    public static final String ROLE = "role_hot_money";
    public static final String LABEL = "游资";
    private static final Set<DataCategory> CATS = Set.of(
        DataCategory.FLOW, DataCategory.NEWS, DataCategory.CONTEXT);

    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final NewsClient newsClient;
    private final SearchRouter searchRouter;
    private String mySummary;
    private String mySentiment;

    public HotMoneyAnalyst(LlmClient fastLlm, DiagnosisMemory memory, NewsClient newsClient) {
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
        LOG.info("Hot-money analyst starting for {}@{}", code, market);
        emit.start("");

        if (market != Market.CN) {
            this.mySentiment = "neutral";
            this.mySummary = "资金流向分析框架当前仅适用A股市场，" + market + "市场跳过";
            NodeOutput.put(ctx, this);
            emit.error("跳过");
            return;
        }

        var context = new StringBuilder();

        // 1. Fund flow data FIRST (highest relevance), with preprocessing hint
        var flowItems = (List<DataItem>) ctx.getAs("cat-flow");
        if (!flowItems.isEmpty()) {
            context.append("=== 资金流向 ===\n");
            context.append("提示：关注主力资金净流向(流入/流出)、超大单vs中小单结构、"
                + "北向资金(沪股通/深股通)净额、大宗交易折溢价。\n");
            for (var item : flowItems)
                context.append(item.toFormattedText()).append("\n");
            context.append("\n");
        }

        // 2. News + Context supplement
        var newsItems = (List<DataItem>) ctx.getAs("cat-news");
        var ctxItems = (List<DataItem>) ctx.getAs("cat-context");
        var suppAll = new ArrayList<DataItem>();
        if (newsItems != null) suppAll.addAll(newsItems);
        if (ctxItems != null) suppAll.addAll(ctxItems);
        var suppItems = suppAll.stream()
            .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
            .toList();
        if (!suppItems.isEmpty()) {
            context.append("=== 新闻/环境 ===\n");
            for (var item : suppItems)
                context.append(item.toFormattedText()).append("\n");
        }

        context.append("\n[你的任务是分析资金流向、游资动向和成交量异常。"
            + "优先从资金流数据中识别主力行为模式。]");

        // 3. Per-role memory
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
            this.mySummary = "游资分析暂不可用(重试后仍失败)";
            emit.error("retry exhausted");
        }
        NodeOutput.put(ctx, this);
        LOG.info("Hot-money analyst done for {} ({} ms)", code, System.currentTimeMillis() - t0);
        emit.done();
    }

    private JsonObject runWithRetry(String name, String context, Market market) {
        try {
            String enriched = Tools.preSearch(searchRouter, "role_hot_money", name,
                "龙虎榜 北向资金 主力资金 游资 成交量",
                "资金流向 板块轮动 主力净流入", market)
                + "\n\n" + context;
            return fastLlm.chatStructured(prompt(market), enriched);
        } catch (Exception e) {
            LOG.warn("Hot-money analysis failed: {}", e.getMessage());
            return null;
        }
    }

    private String prompt(Market m) {
        return """
        You are a capital flow analyst. Analyze shared content first.
        Call searchNews only to calibrate if flow data is missing.

        Framework:
        - Volume anomaly: >2x 20-day avg, turnover >10%% = abnormal
        - Consecutive limit-ups: volume=disagreement, tight=consensus
        - Sector rotation: money exiting one sector enters another
        - Institutional behavior: increases/reductions, research visits

        For A-shares: watch Dragon Tiger Board seats and northbound flow direction.

        Output as JSON: {"role":"role_hot_money","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>",
        "volumeTrend":"放量|缩量|平稳|数据缺失",
        "northboundFlow":"<net inflow/outflow or 数据缺失>",
        "fundFlow":"主力流入|主力流出|资金博弈|无明显信号|数据缺失",
        "conceptSectors":["sector1|change%%","sector2|change%%"],
        "overallJudgment":"主力吸筹|主力出货|游资接力|散户主导|数据不足"}
        """;
    }
}
