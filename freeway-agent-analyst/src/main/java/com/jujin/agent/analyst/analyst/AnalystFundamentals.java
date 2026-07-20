package com.jujin.agent.analyst.analyst;

import com.jujin.agent.data.*;
import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.SearchRouter;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.MarketLabels;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.List;

public final class AnalystFundamentals extends AnalystPreSearch {

    public static final String ROLE = "role_fundamentals";
    public static final String LABEL = "基本面";

    private final FinDataStore finDataStore;

    @Inject
    public AnalystFundamentals(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter,
                                FinDataStore finDataStore) {
        super(fastLlm, memory, searchRouter);
        this.finDataStore = finDataStore;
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

        // 注入结构化财务全景（12字段缓存）— 给基本面LLM + 存FlowContext供Manager/PM
        String structured = buildStructuredFinancials(code, ctx);
        if (!structured.isBlank()) {
            context.append(structured);
            ctx.put(KEY.STRUCTURED_FINANCIALS, structured);
        }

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
    protected String preSearchQuery1() {
        if ("momentum".equals(currentInvestStyle)) return "催化剂 业绩超预期 行业变化";
        if ("garp".equals(currentInvestStyle)) return "行业趋势 竞争格局 财报";
        return "估值 安全边际 护城河 管理层 股东回报";  // value
    }

    @Override
    protected String preSearchQuery2() {
        if ("momentum".equals(currentInvestStyle)) return "盈利预警 重组 政策变动";
        if ("garp".equals(currentInvestStyle)) return "盈利预测 EPS增速 PEG 营收增长";
        return "内在价值 DCF 可比估值 价值回归 催化剂";  // value
    }

    @Override
    protected String prompt(Market m) {
        String label = MarketLabels.marketLabel(m);
        String currency = MarketLabels.currencyLabel(m);
        // 根据投资风格选择分析框架 — currentInvestStyle 由基类 analyze() 注入
        return switch (currentInvestStyle != null ? currentInvestStyle : "value") {
            case "momentum" -> """
            You are a %s fundamental analyst for a momentum-style portfolio.
            Keep it brief — fundamentals are secondary to technicals here.
            Focus only on potential catalyst events, earnings surprises, or sector shifts
            that could break the trend. Do NOT produce a full valuation.

            Output as JSON: {"llm_role":"role_fundamentals","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100>,
                    "llm_summary":"<1-2 sentences, catalysts only>",
                    "fundamentalChange":"无实质变化|经营改善|经营恶化|数据不足"}
            """.formatted(label);
            case "garp" -> """
            You are a professional %s GARP analyst. Focus on PEG-driven valuation.

            STEP 1 — Industry context (use searchNews):
            - Growth drivers, competitive dynamics, industry tailwinds/headwinds

            STEP 2 — Financial Deep Dive:
            - PE, PB, ROE trend, market cap and liquidity (in %s)
            - **PEG = 市盈率(PE) ÷ 净利润复合增速(G)** — THE KEY METRIC
              PEG ≤ 1: GARP标的 | 1~1.5: 偏贵 | > 1.5: 泡沫
            - Revenue/profit growth trajectory, earnings quality
            - Financial health — debt, cash flow

            STEP 3 — Moat & Durability:
            - Competitive advantage, widening or narrowing?
            - What would disrupt this growth story?

            Output as JSON: {"llm_role":"role_fundamentals","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100>,
                    "llm_summary":"<2-4 sentence with PEG and industry context>",
                    "industryOutlook":"扩张|稳定|收缩|不确定",
                    "competitivePosition":"领先|中游|落后|不确定",
                    "valuation":"便宜|合理|偏高|昂贵",
                    "financialHealth":"健康|一般|担忧",
                    "peg":<PEG number or null>,"fundamentalChange":"无实质变化|经营改善|经营恶化|数据不足","moatWidth":"加宽|稳定|收窄|不确定"}
            """.formatted(label, currency);
            default -> """
            You are a professional %s value analyst. Your mission: determine what this
            company is WORTH, why it's CHEAP, and what gets it back to fair value.

            STEP 1 — Intrinsic Value Estimation:
            - What is this business worth? Estimate using:
              * DCF: free cash flow yield × reasonable multiple
              * Comparable: peer PE/PB/EV-EBITDA multiples
              * Asset-based: book value, liquidation value, replacement cost
            - Arrive at a specific intrinsic value estimate (per share).
            - Current price vs intrinsic value = margin of safety.

            STEP 2 — Why The Discount Exists:
            - Why is this stock trading below intrinsic value?
            - Is it a market overreaction (good), a structural issue (neutral),
              or a deteriorating business (bad)?
            - Check: recent earnings miss? sector rotation? regulatory fear?
              low liquidity? ignored by analysts?
            - Distinguish VALUE (temporary problem, strong biz) from VALUE TRAP
              (permanent decline disguised as cheap).

            STEP 3 — Value Realization Catalysts:
            - What specific events will close the gap between price and value?
              * Earnings recovery / margin expansion
              * Spin-off / restructuring / asset sale
              * Industry consolidation / buyout
              * Share buyback / dividend increase
              * New management / strategic pivot
            - On what TIMELINE? (next quarter, 6 months, 1-2 years)
            - If no clear catalyst exists, this is a "cigar butt" — cheap but dead money.

            STEP 4 — Conviction & Position Sizing:
            - Margin of safety = (intrinsic value - current price) / intrinsic value
            - > 50%%: deep value, high conviction
            - 30-50%%: reasonable value
            - 15-30%%: fair, watch for better entry
            - < 15%%: insufficient margin of safety for value approach
            - WIDER margin of safety warrants a HIGHER position.

            Current PE/TTM/PB from real-time quote is provided in the context.
            Use the actual PE, not your training knowledge.

            Output as JSON: {"llm_role":"role_fundamentals","llm_sentiment":"bullish|neutral|bearish","llm_confidence":<0-100>,
                    "llm_summary":"<3-5 sentence in Chinese: intrinsic value estimate,
                     margin of safety, catalyst, and position sizing signal>",
                    "intrinsicValueEstimate":<number, per share>,
                    "currentPrice":<number>,
                    "marginOfSafety":<0-100 %%>,
                    "valueType":"市场误判|结构性问题|价值陷阱|不确定",
                    "catalyst":"<what triggers value realization>",
                    "catalystTimeline":"下季度|半年内|1-2年|不明确",
                    "conviction":"深度价值|合理价值|等待更好时机|缺乏安全边际",
                    "financialHealth":"健康|一般|担忧",
                    "moatWidth":"加宽|稳定|收窄|不确定"}
            """.formatted(label, currency);
        };
    }

    /** 从 12 字段基本面缓存生成结构化数据表，返回文本（空=无数据）。 */
    private String buildStructuredFinancials(String code, FlowContext flowCtx) {
        try {
            var lines = finDataStore.queryHistory(code, LocalDate.now(), 90, 4);
            if (lines.size() < 2) return "";
            var latest = JsonUtils.parseObject(lines.get(0));
            var sb = new StringBuilder("=== 财务全景(结构化) ===\n");

            // 利润表
            double rev = dbl(latest, "revenue") / 1e8;
            double np  = dbl(latest, "netProfit") / 1e8;
            double revYoy   = dbl(latest, "revenueYoy");
            double npYoy    = dbl(latest, "netProfitYoy");
            double grossM   = dbl(latest, "grossMargin");
            double netM     = dbl(latest, "netMargin");
            double roe      = dbl(latest, "roe");
            double eps      = dbl(latest, "eps");
            sb.append(String.format("利润表: 营收%.0f亿(YoY%+.1f%%) 净利%.0f亿(YoY%+.1f%%)\n",
                rev, revYoy, np, npYoy));
            sb.append(String.format("        毛利率%.1f%% 净利率%.1f%% ROE %.1f%% EPS %.2f\n",
                grossM, netM, roe, eps));

            // 资产负债表
            double ta = dbl(latest, "totalAssets") / 1e8;
            double te = dbl(latest, "totalEquity") / 1e8;
            double dr = dbl(latest, "debtRatio");
            double cr = dbl(latest, "currentRatio");
            if (ta > 0) {
                sb.append(String.format("资产负债表: 总资产%.0f亿 净资产%.0f亿 负债率%.1f%% 流动比%.1fx\n",
                    ta, te, dr, cr));
            }

            // 现金流
            double ocfs = dbl(latest, "opCashFlowPerShare");
            if (ocfs != 0 && eps > 0) {
                double cashRatio = ocfs / eps * 100;
                sb.append(String.format("现金流: 每股经营现金流%.2f 现金利润比%.0f%%\n", ocfs, cashRatio));
            }

            // 质量信号
            if (ocfs != 0 && eps > 0 && ocfs / eps < 0.3)
                sb.append("⚠ 现金利润比<30%: 利润质量存疑\n");
            if (ta > 0 && te > 0 && ta / te > 5)
                sb.append("⚠ 权益乘数>5x: 高杠杆风险\n");
            if (roe <= 0)
                sb.append("⚠ ROE为负: 不盈利\n");

            return sb.append('\n').toString();
        } catch (Exception ignored) { return ""; }
    }

    private static double dbl(JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    @Override protected int maxAttempts() { return 3; }
    @Override protected String failMessage() { return "基本面分析暂不可用"; }
}
