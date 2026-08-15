package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.dag.KEY;
import com.jujin.agent.analyst.memory.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import com.jujin.agent.analyst.analyst.AnalystBase;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.data.Freshness;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfo;

public final class AnalystLockup extends AnalystBase {

    public static final String ROLE = "role_lockup";
    public static final String LABEL = "解禁";

    @Inject
    public AnalystLockup(LlmClient fastLlm, DiagnosisMemory memory) {
        super(fastLlm, memory);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "解禁/减持监控框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE),
            DataSpec.of(DataTopic.POLICY, DataSpec.Freshness.NEWS_CYCLE));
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

        // NEWS data
        List<DataItem> newsItems;
        if (session != null && store != null) {
            newsItems = filterByCode(store.query(session, dataSpecs().get(0)), code);
        } else {
            newsItems = filterByCode((List<DataItem>) ctx.getAs(KEY.CAT_NEWS), code);
        }
        if (!newsItems.isEmpty()) {
            newsItems.stream()
                .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
                .map(DataItem::toFormattedText)
                .forEach(s -> context.append(s).append("\n\n"));
        }

        // POLICY data (巨潮资讯公告 — 解禁/减持/质押)
        List<DataItem> policyItems;
        if (session != null && store != null) {
            policyItems = filterByCode(store.query(session, dataSpecs().get(1)), code);
        } else {
            policyItems = filterByCode((List<DataItem>) ctx.getAs(KEY.CAT_POLICY), code);
        }
        if (!policyItems.isEmpty()) {
            context.append("=== 巨潮资讯官方公告 (含减持/解禁/质押信息) ===\n");
            policyItems.stream()
                .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
                .map(DataItem::toFormattedText)
                .forEach(s -> context.append(s).append("\n\n"));
        }

        context.append("\n[你的任务是关注解禁、减持、大股东动向相关风险。"
            + "可使用checkLockup工具专门搜索解禁/减持事件。"
            + "优先从上方巨潮资讯官方公告中提取解禁/减持信息。]");
        return context.toString();
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(prompt(market), context);
    }

    @Override
    protected String prompt(Market m) {
        return """
        You are an A-share lockup/reduction analyst. Start from shared content.
        If lockup/insider details are insufficient, use checkLockup to search.

        Framework:
        - Lockup types: IPO (1-3yr), private placement (6-18m), ESOP, strategic
        - Scale: unlock > 20%% free-float = significant; < 5%% = limited
        - Rules: 5%%+ shareholders max 1%%/90d via bidding, 2%% via block
        - Pre-disclosure: 15 trading days advance notice required
        - Motivation: premium over cost basis = stronger incentive

        Output as JSON: {"llm_role":"role_lockup","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<2-4 sentence analysis in Chinese>",
        "insiderActivity":"增持|减持|无变动|数据缺失",
        "lockupEvents":[{"event":"...","date":"...","scale":"...","impact":"重大|中等|轻微"}],
        "reductionPressure":"重大压力|中等压力|轻微压力|无明显压力",
        "threeMonthRisk":"<assessment in Chinese>"}
        """;
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "解禁分析暂不可用"; }
}
