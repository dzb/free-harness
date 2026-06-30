package com.jujin.agent.analysis.analyst;

import com.jujin.agent.data.*;
import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.MarketLabels;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class MarketAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(MarketAnalyst.class);
    public static final String ROLE = "role_market";
    public static final String LABEL = "技术面";
    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private String mySummary;
    private String mySentiment;

    public MarketAnalyst(LlmClient fastLlm, DiagnosisMemory memory) {
        this.fastLlm = fastLlm;
        this.memory = memory;
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }
    @Override public String summary() { return mySummary; }
    @Override public String sentiment() { return mySentiment; }

    @Override
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(KEY.CODE);
        Market market = ctx.getAs(KEY.MARKET);
        NodeEmitter emit = new NodeEmitter(ROLE, ctx);
        LOG.info("Market analyst starting for {}", code);
        emit.start("");

        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        var ws = ctx.<TechnicalSummary.WeeklySummary>getAs(KEY.WEEKLY_SUMMARY);
        var sb = new StringBuilder(
            ts != null ? ts.toPromptContext() : "技术指标数据不足 (<20根K线)");
        if (ws != null) sb.append(ws.toPromptContext());

        @SuppressWarnings("unchecked")
        List<? extends KLineBar> bars = ctx.getAs(KEY.BARS);
        if (bars != null && !bars.isEmpty()) {
            sb.append("\n\n=== 最近10日OHLCV ===\n");
            int start = Math.max(0, bars.size() - 10);
            for (int i = start; i < bars.size(); i++)
                sb.append(bars.get(i).toOhlcvString()).append("\n");
        }

        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, ROLE);
            if (!hist.isBlank()) sb.insert(0, hist + "\n\n---\n\n");
        }

        String context = sb.toString();
        JsonObject r = runWithRetry(context, market);
        if (r != null) {
            this.mySentiment = NodeEmitter.nv(r, "sentiment", "neutral");
            this.mySummary = NodeEmitter.nv(r, "summary", "无分析");
        } else {
            this.mySentiment = "neutral";
            this.mySummary = "技术分析失败(重试后仍失败)";
            emit.error("retry exhausted");
        }
        NodeOutput.put(ctx, this);
        long elapsed = System.currentTimeMillis() - t0;
        LOG.info("Market analyst done for {} ({} ms)", code, elapsed);
        emit.done();
    }

    private JsonObject runWithRetry(String context, Market market) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fastLlm.chatStructured(prompt(market), context);
            } catch (Exception e) {
                if (attempt == 0) LOG.warn("Market analyst retrying: {}", e.getMessage());
                else LOG.error("Market analyst failed after retry", e);
            }
        }
        return null;
    }

    private String prompt(Market m) {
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
        - Multi-timeframe alignment (daily vs weekly direction)%s

        Output as JSON: {"role":"role_market","sentiment":"bullish|neutral|bearish",
        "summary":"<3-5 sentence analysis in Chinese>"}
        """.formatted(label, extra);
    }
}
