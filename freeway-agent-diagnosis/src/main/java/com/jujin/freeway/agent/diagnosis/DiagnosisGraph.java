package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.data.UsKLineClient.KLineBar;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.Decision;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Multi-step stock diagnosis state machine — supports A-share, US, and HK.
 *
 * <pre>
 *   Step 1: Collect K-line + fundamentals data
 *   Step 2: Parallel analyst reports (market + fundamentals)
 *   Step 3: Research manager synthesizes
 *   Step 4: Bull/Bear debate (1 round)
 *   Step 5: Portfolio manager → final decision
 * </pre>
 */
public final class DiagnosisGraph {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisGraph.class);

    private final LlmClient fastLlm, deepLlm;
    private final QuoteService quoteService;
    private final BaiduKLineClient baiduKLine;
    private final UsQuoteClient usQuote;
    private final UsKLineClient usKLine;
    private final HkQuoteClient hkQuote;
    private final HkKLineClient hkKLine;

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          QuoteService quoteService, BaiduKLineClient baiduKLine) {
        this(fastLlm, deepLlm, quoteService, baiduKLine,
            new UsQuoteClient(), new UsKLineClient(),
            new HkQuoteClient(), new HkKLineClient());
    }

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          QuoteService quoteService, BaiduKLineClient baiduKLine,
                          UsQuoteClient usQuote, UsKLineClient usKLine,
                          HkQuoteClient hkQuote, HkKLineClient hkKLine) {
        this.fastLlm = fastLlm;
        this.deepLlm = deepLlm;
        this.quoteService = quoteService;
        this.baiduKLine = baiduKLine;
        this.usQuote = usQuote;
        this.usKLine = usKLine;
        this.hkQuote = hkQuote;
        this.hkKLine = hkKLine;
    }

    /** Run full diagnosis for A-share (backward compatible). */
    public DiagnosisResult diagnose(String ticker) throws IOException, InterruptedException {
        return diagnose(ticker, Market.CN);
    }

    /** Run full diagnosis pipeline for any market. */
    public DiagnosisResult diagnose(String ticker, Market market) throws IOException, InterruptedException {
        String code = TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting diagnosis for {} ({}) market={}", ticker, code, market);

        // ── Step 1: Collect data ──────────────────────────────
        String name;
        String dataContext;
        switch (market) {
            case US -> {
                GlobalQuote q = usQuote.fetch(code);
                name = q != null ? q.name() : code;
                List<KLineBar> bars = usKLine.fetch(code, 60);
                dataContext = buildUsContext(code, name, q, bars);
            }
            case HK -> {
                GlobalQuote q = hkQuote.fetch(code);
                name = q != null ? q.name() : code;
                List<HkKLineClient.KLineBar> bars;
                try { bars = hkKLine.fetchHk(code, "6mo"); }
                catch (Exception e) {
                    LOG.warn("Yahoo K-line unavailable for HK {}: {}", code, e.getMessage());
                    bars = List.of();
                }
                dataContext = buildHkContext(code, name, q, bars);
            }
            default -> {
                StockQuote quote = quoteService.snapshot(code);
                name = quote.name();
                List<BaiduKLineClient.BaiduKLine> bars = baiduKLine.fetchRecent(code, 60);
                dataContext = buildCnContext(code, name, quote, bars);
            }
        }

        // ── Step 2: Analyst reports ───────────────────────────
        LOG.info("Step 2: Analyst reports");
        DiagnosisResult.AnalystReport marketRpt = runAnalyst("market",
            AnalystPrompt.marketAnalyst(market), dataContext);
        DiagnosisResult.AnalystReport fundRpt = runAnalyst("fundamentals",
            AnalystPrompt.fundamentalsAnalyst(market), dataContext);
        List<DiagnosisResult.AnalystReport> reports = List.of(marketRpt, fundRpt);

        // ── Step 3: Research manager ──────────────────────────
        LOG.info("Step 3: Research manager");
        String reportsCtx = "技术面分析:\n" + marketRpt.summary() +
            "\n\n基本面分析:\n" + fundRpt.summary();
        JsonObject thesis = deepLlm.chatStructured(AnalystPrompt.researchManager(market), reportsCtx);
        String thesisText = nv(thesis, "thesis", reportsCtx);

        // ── Step 4: Bull/Bear debate ──────────────────────────
        LOG.info("Step 4: Debate");
        String debateFmt = AnalystPrompt.debatePrompt(market);
        String bullArg = runDebate("bull", "bullish", thesisText, debateFmt);
        String bearArg = runDebate("bear", "bearish", thesisText, debateFmt);
        String debateSummary = "多方观点:\n" + bullArg + "\n\n空方观点:\n" + bearArg;

        // ── Step 5: Portfolio manager ─────────────────────────
        LOG.info("Step 5: Portfolio manager decision");
        JsonObject decision = deepLlm.chatStructured(AnalystPrompt.portfolioManager(market),
            thesisText + "\n\n辩论:\n" + debateSummary);

        Decision dec = switch (nv(decision, "decision", "HOLD")) {
            case "BUY" -> Decision.BUY;
            case "SELL" -> Decision.SELL;
            default -> Decision.HOLD;
        };
        BigDecimal conf = new BigDecimal(nv(decision, "confidence", "50"));

        return new DiagnosisResult(code, name, LocalDate.now().toString(),
            dec, conf, nv(decision, "reasoning", ""), reports, debateSummary);
    }

    // ── Analysts & debate ────────────────────────────────────

    private DiagnosisResult.AnalystReport runAnalyst(String role, String systemPrompt,
                                                      String data) throws IOException, InterruptedException {
        JsonObject r = fastLlm.chatStructured(systemPrompt, data);
        return new DiagnosisResult.AnalystReport(role,
            nv(r, "summary", "No analysis produced"),
            nv(r, "sentiment", "neutral"));
    }

    private String runDebate(String role, String stance, String thesis,
                              String debateFmt) throws IOException, InterruptedException {
        String prompt = String.format(debateFmt, role, stance, thesis, role);
        JsonObject r = fastLlm.chatStructured(
            "You are an investment researcher. Output only valid JSON.", prompt);
        return nv(r, "argument", "");
    }

    // ── Data contexts per market ─────────────────────────────

    private static String buildCnContext(String code, String name, StockQuote q,
                                          List<BaiduKLineClient.BaiduKLine> bars) {
        StringBuilder sb = new StringBuilder();
        sb.append("股票: ").append(name).append(" (").append(code).append(")\n");
        sb.append("市场: A股\n");
        sb.append("分析日期: ").append(LocalDate.now()).append("\n\n");

        sb.append("基本面数据:\n");
        sb.append("  现价(元): ").append(q.curPrice()).append("\n");
        sb.append("  PE(TTM): ").append(q.peTTM()).append("\n");
        sb.append("  PB: ").append(q.pb()).append("\n");
        sb.append("  总市值(亿): ").append(q.totalValue()).append("\n\n");

        appendBaiduBars(sb, bars);
        return sb.toString();
    }

    private static String buildUsContext(String code, String name, GlobalQuote q,
                                          List<KLineBar> bars) {
        StringBuilder sb = new StringBuilder();
        sb.append("股票: ").append(name).append(" (").append(code).append(")\n");
        sb.append("市场: 美股\n");
        sb.append("分析日期: ").append(LocalDate.now()).append("\n\n");

        sb.append("基本面数据:\n");
        if (q != null) {
            sb.append("  现价(USD): ").append(q.curPrice()).append("\n");
            if (q.pe() != null) sb.append("  PE: ").append(q.pe()).append("\n");
            if (q.pb() != null) sb.append("  PB: ").append(q.pb()).append("\n");
            if (q.marketCap() != null) sb.append("  市值(亿USD): ").append(q.marketCap()).append("\n");
            if (q.eps() != null) sb.append("  EPS: ").append(q.eps()).append("\n");
            if (q.high52w() != null) sb.append("  52周高: ").append(q.high52w()).append("\n");
            if (q.low52w() != null) sb.append("  52周低: ").append(q.low52w()).append("\n");
            if (q.changePct() != null) sb.append("  涨跌幅: ").append(q.changePct()).append("%\n");
        }
        sb.append("\n");
        appendUsBars(sb, bars);
        return sb.toString();
    }

    private static String buildHkContext(String code, String name, GlobalQuote q,
                                          List<HkKLineClient.KLineBar> bars) {
        StringBuilder sb = new StringBuilder();
        sb.append("股票: ").append(name).append(" (").append(code).append(")\n");
        sb.append("市场: 港股\n");
        sb.append("分析日期: ").append(LocalDate.now()).append("\n\n");

        sb.append("基本面数据:\n");
        if (q != null) {
            sb.append("  现价(HKD): ").append(q.curPrice()).append("\n");
            if (q.pe() != null) sb.append("  PE: ").append(q.pe()).append("\n");
            if (q.pb() != null) sb.append("  PB: ").append(q.pb()).append("\n");
            if (q.marketCap() != null) sb.append("  市值(亿HKD): ").append(q.marketCap()).append("\n");
            if (q.high52w() != null) sb.append("  52周高: ").append(q.high52w()).append("\n");
            if (q.low52w() != null) sb.append("  52周低: ").append(q.low52w()).append("\n");
            if (q.changePct() != null) sb.append("  涨跌幅: ").append(q.changePct()).append("%\n");
        }
        sb.append("\n");
        appendHkBars(sb, bars);
        return sb.toString();
    }

    private static void appendBaiduBars(StringBuilder sb, List<BaiduKLineClient.BaiduKLine> bars) {
        sb.append("最近60个交易日K线数据 (日期, 开, 高, 低, 收, 量):\n");
        int show = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",")
              .append(b.open()).append(",").append(b.high()).append(",")
              .append(b.low()).append(",").append(b.close()).append(",")
              .append(b.volume());
            if (b.ma5() != null) sb.append(",MA5=").append(b.ma5());
            if (b.ma10() != null) sb.append(",MA10=").append(b.ma10());
            if (b.ma20() != null) sb.append(",MA20=").append(b.ma20());
            sb.append("\n");
        }
    }

    private static void appendUsBars(StringBuilder sb, List<KLineBar> bars) {
        sb.append("最近60个交易日K线数据 (日期, 开, 高, 低, 收, 量):\n");
        int show = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",")
              .append(b.open()).append(",").append(b.high()).append(",")
              .append(b.low()).append(",").append(b.close()).append(",")
              .append(b.volume()).append("\n");
        }
    }

    private static void appendHkBars(StringBuilder sb, List<HkKLineClient.KLineBar> bars) {
        sb.append("K线数据 (日期, 开, 高, 低, 收, 量):\n");
        int show = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - show); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",")
              .append(b.open()).append(",").append(b.high()).append(",")
              .append(b.low()).append(",").append(b.close()).append(",")
              .append(b.volume()).append("\n");
        }
        if (bars.isEmpty()) sb.append("(Yahoo K-line unavailable — using fundamental data only)\n");
    }

    private static String nv(JsonObject obj, String key, String def) {
        if (obj == null) return def;
        String v = obj.getString(key);
        return v != null ? v : def;
    }
}
