package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.BaiduKLineClient;
import com.jujin.freeway.agent.data.QuoteService;
import com.jujin.freeway.agent.data.StockQuote;
import com.jujin.freeway.agent.data.TickerNormalizer;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.Decision;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Multi-step stock diagnosis state machine.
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

    public DiagnosisGraph(LlmClient fastLlm, LlmClient deepLlm,
                          QuoteService quoteService, BaiduKLineClient baiduKLine) {
        this.fastLlm = fastLlm;
        this.deepLlm = deepLlm;
        this.quoteService = quoteService;
        this.baiduKLine = baiduKLine;
    }

    /** Run full diagnosis pipeline. */
    public DiagnosisResult diagnose(String ticker) throws IOException, InterruptedException {
        String code = TickerNormalizer.normalize(ticker);
        LOG.info("Starting diagnosis for {} ({})", ticker, code);

        // ── Step 1: Collect data ──────────────────────────────
        StockQuote quote = quoteService.snapshot(code);
        String name = quote.name();
        List<BaiduKLineClient.BaiduKLine> bars = baiduKLine.fetchRecent(code, 60);
        String dataContext = buildDataContext(code, name, quote, bars);

        // ── Step 2: Analyst reports (sequential for simplicity) ─
        LOG.info("Step 2: Analyst reports");
        DiagnosisResult.AnalystReport marketRpt = runAnalyst(
            "market", AnalystPrompt.MARKET_ANALYST, dataContext);
        DiagnosisResult.AnalystReport fundRpt = runAnalyst(
            "fundamentals", AnalystPrompt.FUNDAMENTALS_ANALYST, dataContext);
        List<DiagnosisResult.AnalystReport> reports = List.of(marketRpt, fundRpt);

        // ── Step 3: Research manager ──────────────────────────
        LOG.info("Step 3: Research manager");
        String reportsCtx = "技术面分析:\n" + marketRpt.summary() +
            "\n\n基本面分析:\n" + fundRpt.summary();
        JsonObject thesis = deepLlm.chatStructured(AnalystPrompt.RESEARCH_MANAGER, reportsCtx);
        String thesisText = nv(thesis, "thesis", reportsCtx);

        // ── Step 4: Bull/Bear debate ──────────────────────────
        LOG.info("Step 4: Debate");
        String bullArg = runDebate("bull", "bullish", thesisText);
        String bearArg = runDebate("bear", "bearish", thesisText);
        String debateSummary = "多方观点:\n" + bullArg + "\n\n空方观点:\n" + bearArg;

        // ── Step 5: Portfolio manager ─────────────────────────
        LOG.info("Step 5: Portfolio manager decision");
        JsonObject decision = deepLlm.chatStructured(AnalystPrompt.PORTFOLIO_MANAGER,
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

    private DiagnosisResult.AnalystReport runAnalyst(String role, String systemPrompt,
                                                      String data) throws IOException, InterruptedException {
        JsonObject r = fastLlm.chatStructured(systemPrompt, data);
        return new DiagnosisResult.AnalystReport(role,
            nv(r, "summary", "No analysis produced"),
            nv(r, "sentiment", "neutral"));
    }

    private String runDebate(String role, String stance, String thesis) throws IOException, InterruptedException {
        String prompt = String.format(AnalystPrompt.DEBATE_PROMPT, role, stance, thesis, role);
        JsonObject r = fastLlm.chatStructured(
            "You are an A-share investment researcher. Output only valid JSON.", prompt);
        return nv(r, "argument", "");
    }

    private static String buildDataContext(String code, String name, StockQuote q,
                                            List<BaiduKLineClient.BaiduKLine> bars) {
        StringBuilder sb = new StringBuilder();
        sb.append("股票: ").append(name).append(" (").append(code).append(")\n");
        sb.append("分析日期: ").append(LocalDate.now()).append("\n\n");

        sb.append("基本面数据:\n");
        sb.append("  现价: ").append(q.curPrice()).append("\n");
        sb.append("  PE(TTM): ").append(q.peTTM()).append("\n");
        sb.append("  PB: ").append(q.pb()).append("\n");
        sb.append("  总市值(亿): ").append(q.totalValue()).append("\n\n");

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
        return sb.toString();
    }

    private static String nv(JsonObject obj, String key, String def) {
        if (obj == null) return def;
        String v = obj.getString(key);
        return v != null ? v : def;
    }
}
