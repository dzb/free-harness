package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.dag.KEY;
import com.jujin.agent.analyst.memory.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.prompt.MarketLabels;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import com.jujin.agent.analyst.analyst.AnalystBase;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfo;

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
    protected String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        String extra = m == Market.US
            ? "\n- Compare valuation to S&P 500 peers and sector averages"
            : m == Market.HK
              ? "\n- Consider AH premium/discount and Southbound flow"
              : "\n- Consider A-share policy and sector rotation";
        return """
        You are a professional %s technical analyst. Analyze the provided K-line data
        and pre-computed technical indicators, then produce a concise report in Chinese.

        Consider:
        - Trend direction (bullish / bearish / sideways)
        - Support and resistance levels (from the pre-computed key levels)
        - Volume patterns (accumulation / distribution) and any divergence
        - Multi-timeframe alignment (daily vs weekly vs monthly direction)%s

        Output as JSON: {"llm_role":"role_market","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
        "llm_summary":"<3-5 sentence analysis in Chinese>"}
        """.formatted(label, extra);
    }

    @Override protected String failMessage() { return "技术分析失败(重试后仍失败)"; }
}
