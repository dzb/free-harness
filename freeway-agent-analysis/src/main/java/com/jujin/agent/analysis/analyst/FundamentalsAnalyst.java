package com.jujin.agent.analysis.analyst;

import com.jujin.agent.data.*;
import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.MarketLabels;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataItem;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class FundamentalsAnalyst implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsAnalyst.class);
    public static final String ROLE = "fundamentals";
    public static final String LABEL = "基本面";
    private final LlmClient fastLlm;
    private final DiagnosisMemory memory;
    private final NewsClient newsClient;
    private final SearchRouter searchRouter;

    public FundamentalsAnalyst(LlmClient fastLlm, DiagnosisMemory memory, NewsClient newsClient) {
        this.fastLlm = fastLlm;
        this.memory = memory;
        this.newsClient = newsClient;
        this.searchRouter = new SearchRouter(newsClient, new XueqiuClient());
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override
    @SuppressWarnings("unchecked")
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code = ctx.getAs(DiagnosisKeys.CODE);
        Market market = ctx.getAs(DiagnosisKeys.MARKET);
        NodeEmitter emit = new NodeEmitter(ROLE, ctx);
        LOG.info("Fundamentals analyst starting for {}", code);
        emit.start("");

        var context = new StringBuilder();

        // Current price from technical summary
        var faTs = ctx.<com.jujin.agent.data.indicator.TechnicalSummary>getAs(DiagnosisKeys.TECHNICAL_SUMMARY);
        if (faTs != null)
            context.append("最新收盘: ").append(faTs.latestClose())
                .append(" | 60日最高: ").append(faTs.high60d())
                .append(" | 60日最低: ").append(faTs.low60d()).append("\n\n");

        // 1. Structured financial data (from FINANCIALS adapters)
        var finItems = (List<DataItem>) ctx.getAs(DiagnosisKeys.categorizedData("FUNDAMENTALS"));
        if (!finItems.isEmpty()) {
            context.append("=== 基本面数据 ===\n");
            for (var item : finItems)
                context.append(item.toFormattedText()).append("\n\n");
        }

        // 2. Industry context (from CONTEXT adapters)
        var ctxItems = (List<DataItem>) ctx.getAs(DiagnosisKeys.categorizedData("CONTEXT"));
        if (!ctxItems.isEmpty()) {
            context.append("=== 行业/市场环境 ===\n");
            for (var item : ctxItems)
                context.append(item.toFormattedText()).append("\n\n");
        }

        // 3. Per-role memory
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, ROLE);
            if (!hist.isBlank())
                context.insert(0, hist + "\n\n---\n\n");
        }

        String ctxStr = context.toString();
        JsonObject r = runWithRetry(ctxStr, market);
        if (r != null) {
            ctx.put(DiagnosisKeys.analystSummary(ROLE), NodeEmitter.nv(r, "summary", "无分析"));
            ctx.put(DiagnosisKeys.analystSentiment(ROLE), NodeEmitter.nv(r, "sentiment", "neutral"));
            LOG.info("Fundamentals analyst done for {} ({} ms)", code, System.currentTimeMillis() - t0);
            emit.done();
        } else {
            ctx.put(DiagnosisKeys.analystSummary(ROLE), "基本面分析失败(重试后仍失败)");
            ctx.put(DiagnosisKeys.analystSentiment(ROLE), "neutral");
            emit.error("retry exhausted");
        }
    }

    private JsonObject runWithRetry(String context, Market market) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fastLlm.chatWithTools(prompt(market), context, Tools.SEARCH_NEWS,
                    (toolName, args) -> Tools.execute(toolName, args, searchRouter, "FundamentalsAnalyst", market), 2);
            } catch (Exception e) {
                if (attempt == 0) LOG.warn("Fundamentals retrying: {}", e.getMessage());
                else LOG.error("Fundamentals failed after retry", e);
            }
        }
        return null;
    }

    private String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        String currency = MarketLabels.currencyLabel(m);
        return """
        You are a professional %s fundamental analyst. Go beyond static ratios —
        understand the BUSINESS behind the numbers. This analysis feeds a contrarian
        investment strategy: when market sentiment is excessively bearish but the
        business is intact, that is a buying opportunity.

        STEP 1 — Industry Vision (use searchNews tool):
        Before judging the company, understand its ecosystem:
        - Search for: "[company/product] industry trends (行业趋势)"
        - What are the growth drivers? What could disrupt this industry?
        - Search for: "[company] competitors (竞争对手) comparison"
        - Where does this company rank vs peers in market share & margins?
        - What technological or regulatory shifts are reshaping this sector?
        - Is this a growing pie or a shrinking one?

        STEP 2 — Financial Deep Dive:
        - PE relative to historical range and industry average
        - PB relative to net asset value, ROE trend trajectory
        - Market cap and liquidity (in %s)
        - Growth outlook — revenue/profit growth trajectory, earnings quality
        - Financial health — debt level, cash position, operating cash flow

        STEP 3 — Moat & Durability:
        - What is the company's competitive advantage? Is it widening or narrowing?
        - Has the business fundamentally changed since the last analysis?
        - What would it take for a competitor to displace them?

        Output as JSON: {"role":"fundamentals","sentiment":"bullish|neutral|bearish",
                "summary":"<3-5 sentence in Chinese, with industry context>",
                "industryOutlook":"扩张|稳定|收缩|不确定",
                "competitivePosition":"领先|中游|落后|不确定",
                "valuation":"便宜|合理|偏高|昂贵",
                "financialHealth":"健康|一般|担忧",
                "fundamentalChange":"无实质变化|经营改善|经营恶化|数据不足",
                "moatWidth":"加宽|稳定|收窄|不确定"}
        """.formatted(label, currency);
    }
}
