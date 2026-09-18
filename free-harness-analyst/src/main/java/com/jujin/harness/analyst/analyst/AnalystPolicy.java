package com.jujin.harness.analyst.analyst;

import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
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


public final class AnalystPolicy extends AnalystBase {

    public static final String ROLE = "role_policy";
    public static final String LABEL = "政策";

    @Inject
    public AnalystPolicy(LlmClient fastLlm, DiagnosisMemory memory) {
        super(fastLlm, memory);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected boolean supportsMarket(Market m) { return m == Market.CN; }
    @Override protected String skipMessage(Market m) { return "政策分析框架当前仅适用A股市场，" + m + "市场跳过"; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.NEWS, DataSpec.Freshness.NEWS_CYCLE),
            DataSpec.of(DataTopic.INDUSTRY, DataSpec.Freshness.NEWS_CYCLE));
    }

    @Override
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);

        var newsItems = filterByCode(fetch(dataSpecs().get(0)), code);
        var ctxItems = filterByCode(fetch(dataSpecs().get(1)), code);
        var combined = new ArrayList<DataItem>();
        combined.addAll(newsItems);
        combined.addAll(ctxItems);
        var context = identity != null ? anchor(identity, info) : anchor(name, code);
        if (!combined.isEmpty()) {
            context += combined.stream()
                .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
                .map(DataItem::toFormattedText)
                .collect(java.util.stream.Collectors.joining("\n\n"));
        }
        context += "\n\n[你的任务是从政策角度分析，评估宏观/监管/产业政策影响。使用五层框架：宏观→监管→产业→地方→国际。"
            + "可使用searchRegulation专门搜索监管文件。]";
        return context;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(prompt(market), context);
    }

    @Override
    protected String domainPrompt(Market m) {
        return """
        You are an A-share policy analyst. Analyze the provided content through
        the policy lens. Start from shared news. If policy-specific details are
        sparse, call searchRegulation to find regulatory documents.

        Five-layer policy framework:
        1. Macro: monetary (RRR/interest rate/MLF/LPR), fiscal (bonds/tax), FX
        2. Regulatory: CSRC (IPO/refinancing/reduction/delisting), CBIRC, NDRC
        3. Industrial: State Council/ministry support or restriction
        4. Local: regional support (free trade zones, local industry funds)
        5. International: US-China relations, export controls, tariffs, sanctions

        Force grading: Guidance < Ministry Notice < State Council Document < Law.
        Time window: short-term (1-2w) / medium-term (1-3m) / long-term (6m+).

        必答 (每条须写明发文层级与时间):
        - 最关键的一条政策: 发文主体 + 层级效力 + 对该公司的传导路径
        - 传导链条: 政策 → 行业 → 公司业绩 → 股价, 逐环说明强度与滞后期
        - 是否仅为预期/表态, 还是有可执行的落地条款
        - 反向风险: 有无正在酝酿的收紧性或限制性政策
        - 结论: 政策面偏多/偏空/中性, 以及何时见效

        Output as JSON: {"llm_role":"role_policy","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<中文报告: 关键政策、传导链条、落地程度、反向风险>",
        "policyEvents":[{"event":"...","issuer":"...","date":"...","impact":"利好|利空|中性","strength":"强|中|弱"}],
        "transmissionChain":"<政策→行业→业绩→股价 的传导与滞后>",
        "industryDirection":"扶持|限制|中性",
        "overallRating":"重大利好|利好|中性|利空|重大利空",
        "timeWindow":"短期脉冲|中期趋势|长期结构性",
        "llm_falsifier":"<出现什么政策变化即证伪你的判断>"}
        """;
    }

    @Override protected int maxAttempts() { return 2; }
    @Override protected String failMessage() { return "政策分析暂不可用"; }
}
