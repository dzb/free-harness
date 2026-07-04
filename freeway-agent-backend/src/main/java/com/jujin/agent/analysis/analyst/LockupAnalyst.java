package com.jujin.agent.analysis.analyst;

import com.jujin.agent.data.*;
import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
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

public final class LockupAnalyst extends BaseAnalyst {

    public static final String ROLE = "role_lockup";
    public static final String LABEL = "解禁";

    @Inject
    public LockupAnalyst(LlmClient fastLlm, DiagnosisMemory memory) {
        super(fastLlm, memory);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "解禁/减持监控框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var session = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        var store = ctx.<LocalDataStore>getAs(KEY.DATA_STORE);

        List<DataItem> items;
        if (session != null && store != null) {
            items = filterByCode(store.query(session, dataSpecs().get(0)), code);
        } else {
            items = filterByCode((List<DataItem>) ctx.getAs(KEY.CAT_NEWS), code);
        }

        var context = new StringBuilder(anchor(name, code));
        if (!items.isEmpty()) {
            items.stream()
                .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
                .map(DataItem::toFormattedText)
                .forEach(s -> context.append(s).append("\n\n"));
        }
        context.append("\n[你的任务是关注解禁、减持、大股东动向相关风险。"
            + "可使用checkLockup工具专门搜索解禁/减持事件。]");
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

        Output as JSON: {"llm_role":"role_lockup","llm_sentiment":"bullish|neutral|bearish",
        "llm_summary":"<2-4 sentence analysis in Chinese>",
        "insiderActivity":"增持|减持|无变动|数据缺失",
        "lockupEvents":[{"event":"...","date":"...","scale":"...","impact":"重大|中等|轻微"}],
        "reductionPressure":"重大压力|中等压力|轻微压力|无明显压力",
        "threeMonthRisk":"<assessment in Chinese>"}
        """;
    }

    @Override protected String failMessage() { return "解禁分析暂不可用(重试后仍失败)"; }
}
