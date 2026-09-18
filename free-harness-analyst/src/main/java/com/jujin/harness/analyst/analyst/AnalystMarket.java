package com.jujin.harness.analyst.analyst;

import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.prompt.MarketLabels;
import com.jujin.harness.data.indicator.TechnicalSummary;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.StockInfo;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;


public final class AnalystMarket extends AnalystBase {

    public static final String ROLE = "role_market";
    public static final String LABEL = "技术面";

    @Inject
    public AnalystMarket(LlmClient fastLlm, DiagnosisMemory memory) {
        super(fastLlm, memory);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected int maxAttempts() { return 2; }

    @Override
    @SuppressWarnings("unchecked")
    protected String buildContext(FlowContext ctx, String code, String name, Market market) {
        var identity = ctx.<StockIdentity>getAs(KEY.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(KEY.STOCK_INFO);
        var anchorText = identity != null ? anchor(identity, info) : anchor(name, code);

        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        var ws = ctx.<TechnicalSummary.WeeklySummary>getAs(KEY.WEEKLY_SUMMARY);
        var ms = ctx.<TechnicalSummary.MonthlySummary>getAs(KEY.MONTHLY_SUMMARY);
        var sb = new StringBuilder(anchorText);
        sb.append(ts != null ? ts.toPromptContext() : "技术指标数据不足 (<20根K线)");
        if (ws != null) sb.append(ws.toPromptContext());
        if (ms != null) sb.append(ms.toPromptContext());

        List<? extends KLineBar> bars = ctx.getAs(KEY.BARS);
        if (bars != null && !bars.isEmpty()) {
            sb.append("\n\n=== 最近10日OHLCV ===\n");
            int start = Math.max(0, bars.size() - 10);
            for (int i = start; i < bars.size(); i++)
                sb.append(bars.get(i).toOhlcvString()).append("\n");
        }
        return sb.toString();
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        return fastLlm.chatStructured(prompt(market), context);
    }

    @Override
    protected String domainPrompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        String extra = m == Market.US
            ? "\n- Compare valuation to S&P 500 peers and sector averages"
            : m == Market.HK
              ? "\n- Consider AH premium/discount and Southbound flow"
              : "\n- Consider A-share policy and sector rotation";
        return """
        You are a professional %s technical analyst. Analyze the provided K-line data
        and pre-computed technical indicators, then produce a report in Chinese.

        必答 (每条都必须写出所依据的具体指标值, 不得泛泛而谈):
        - 趋势判定: 多/空/震荡, 并指明是哪个指标给出的 (均线排列 / MACD / 价格结构)
        - 关键价位: 支撑与阻力的具体价格, 以及当前价与它们的距离
        - 量能: 量比数值 + 放量还是缩量, 与价格方向是否配合 (即有无量价背离)
        - 多周期一致性: 日线 vs 周线 vs 月线是否同向; 若冲突, 以哪个为准、为什么%s
        - 技术路径: 未来 5-10 个交易日向上/向下/横盘三选一, 并给出触发价位

        Output as JSON: {"llm_role":"role_market","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<中文报告: 趋势判定、关键价位、量能、多周期一致性、技术路径>",
        "keyLevels":{"support":<number>,"resistance":<number>},
        "trendStage":"启动|中继|末段|震荡|破位",
        "volumeConfirmation":"有效放量|缩量存疑|量价背离|无明显信号",
        "llm_falsifier":"<出现什么可观测的技术信号即证伪你的判断, 须含具体价位>"}
        """.formatted(label, extra);
    }

    @Override protected String failMessage() { return "技术分析失败(重试后仍失败)"; }
}
