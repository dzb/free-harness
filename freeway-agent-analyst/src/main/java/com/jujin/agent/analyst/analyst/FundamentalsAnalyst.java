package com.jujin.agent.analyst.analyst;

import com.jujin.agent.data.*;
import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.MarketLabels;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;

public final class FundamentalsAnalyst extends PreSearchAnalyst {

    public static final String ROLE = "role_fundamentals";
    public static final String LABEL = "基本面";

    @Inject
    public FundamentalsAnalyst(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory, searchRouter);
    }

    @Override public String role() { return ROLE; }
    @Override public String label() { return LABEL; }

    @Override protected List<DataSpec> dataSpecs() {
        return List.of(
            DataSpec.of(DataTopic.FINANCIALS, DataSpec.Freshness.FUNDAMENTAL),
            DataSpec.of(DataTopic.INDUSTRY, DataSpec.Freshness.NEWS_CYCLE));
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

        var ts = ctx.<TechnicalSummary>getAs(KEY.TECHNICAL_SUMMARY);
        if (ts != null)
            context.append("最新收盘: ").append(ts.latestClose())
                .append(" | 60日最高: ").append(ts.high60d())
                .append(" | 60日最低: ").append(ts.low60d()).append("\n");

        // 注入当前实时估值,避免 LLM 凭空推算
        var qPe = ctx.<String>getAs(KEY.QUOTE_PE);
        var qPeTtm = ctx.<String>getAs(KEY.QUOTE_PE_TTM);
        var qPb = ctx.<String>getAs(KEY.QUOTE_PB);
        if (qPe != null) context.append("当前PE: ").append(qPe);
        if (qPeTtm != null) context.append(" | PE(TTM): ").append(qPeTtm);
        if (qPb != null) context.append(" | PB: ").append(qPb);
        if (qPe != null || qPb != null) context.append("\n\n");

        var finItems = filterByCode(
            (session != null && store != null)
                ? store.query(session, dataSpecs().get(0))
                : (List<DataItem>) ctx.getAs(KEY.CAT_FUNDAMENTALS), code);
        if (!finItems.isEmpty()) {
            context.append("=== 基本面数据 ===\n");
            for (var item : finItems)
                context.append(item.toFormattedText()).append("\n\n");
        }

        var ctxItems = filterByCode(
            (session != null && store != null)
                ? store.query(session, dataSpecs().get(1))
                : (List<DataItem>) ctx.getAs(KEY.CAT_CONTEXT), code);
        if (!ctxItems.isEmpty()) {
            context.append("=== 行业/市场环境 ===\n");
            for (var item : ctxItems)
                context.append(item.toFormattedText()).append("\n\n");
        }

        return context.toString();
    }

    @Override
    protected String preSearchQuery1() { return "行业趋势 竞争格局 财报"; }

    @Override
    protected String preSearchQuery2() { return "盈利预测 EPS增速 PEG 营收增长"; }

    @Override
    protected String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        String currency = MarketLabels.currencyLabel(m);
        return """
        You are a professional %s fundamental analyst. Go beyond static ratios —
        understand the BUSINESS behind the numbers.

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
        - **PEG (Price/Earnings to Growth) — THE KEY GARP METRIC**:
          PEG = 市盈率(PE) ÷ 净利润复合增速(G)
          从历史EPS数据估算近3年净利润CAGR作为G，用当前PE计算PEG。
          PEG ≤ 1: GARP标的   PEG 1~1.5: 偏贵   PEG > 1.5: 泡沫   PEG < 0.3且低增速: 价值股
        - Growth outlook — revenue/profit growth trajectory, earnings quality
        - Financial health — debt level, cash position, operating cash flow

        STEP 3 — Moat & Durability:
        - What is the company's competitive advantage? Is it widening or narrowing?
        - Has the business fundamentally changed since the last analysis?
        - What would it take for a competitor to displace them?

        Output as JSON: {"llm_role":"role_fundamentals","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100, self-assessed certainty>,
                "llm_summary":"<3-5 sentence in Chinese, with industry context and PEG数值>",
                "industryOutlook":"扩张|稳定|收缩|不确定",
                "competitivePosition":"领先|中游|落后|不确定",
                "valuation":"便宜|合理|偏高|昂贵",
                "financialHealth":"健康|一般|担忧",
                "peg":<numeric PEG value, or null if cannot compute>,"
                "fundamentalChange":"无实质变化|经营改善|经营恶化|数据不足",
                "moatWidth":"加宽|稳定|收窄|不确定"}
        """.formatted(label, currency);
    }

    @Override protected int maxAttempts() { return 3; }
    @Override protected String failMessage() { return "基本面分析暂不可用"; }
}
