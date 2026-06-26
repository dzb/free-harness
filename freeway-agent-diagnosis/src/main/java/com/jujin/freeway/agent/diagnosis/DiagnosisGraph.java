package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.AnalystReport;
import com.jujin.freeway.agent.diagnosis.DiagnosisResult.Decision;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Multi-market stock diagnosis as a freeway-flow DAG.
 *
 * <pre>
 * Start → Collect → MarketAnalyst → FundamentalsAnalyst
 *   → Manager → BullDebate → BearDebate → PortfolioManager → End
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

    public DiagnosisResult diagnose(String ticker) { return diagnose(ticker, Market.CN); }

    public DiagnosisResult diagnose(String ticker, Market market) {
        String code = TickerResolver.resolve(ticker);
        if (code == null) code = TickerNormalizer.normalize(ticker, market);
        LOG.info("Starting flow diagnosis for {} ({}) market={}", ticker, code, market);

        Graph graph = Graph.create("stock-diagnosis", spec -> {
            spec.addStart("s").linkAdd("collect");
            spec.addActivity("collect").task("@collect").linkAdd("market");
            spec.addActivity("market").task("@market").linkAdd("fundamentals");
            spec.addActivity("fundamentals").task("@fundamentals").linkAdd("manager");
            spec.addActivity("manager").task("@manager").linkAdd("bull");
            spec.addActivity("bull").task("@bull").linkAdd("bear");
            spec.addActivity("bear").task("@bear").linkAdd("pm");
            spec.addActivity("pm").task("@pm").linkAdd("e");
            spec.addEnd("e");
        });

        FlowDriver driver = FlowDriverDefault.builder()
            .container(this::resolveTask)
            .build();

        FlowEngine engine = FlowEngine.newInstance(driver);
        FlowContext ctx = FlowContext.of();
        ctx.put("code", code);
        ctx.put("market", market);

        engine.eval(graph, ctx);
        return buildResult(code, ctx);
    }

    private TaskComponent resolveTask(String name) {
        return switch (name) {
            case "collect"      -> this::collectData;
            case "market"       -> (c, n) -> runAnalyst("market", AnalystPrompt.MARKET_ANALYST, c);
            case "fundamentals" -> (c, n) -> runAnalyst("fundamentals", AnalystPrompt.FUNDAMENTALS_ANALYST, c);
            case "manager"      -> this::synthesize;
            case "bull"         -> (c, n) -> runDebate("bull", "bullish", c);
            case "bear"         -> (c, n) -> runDebate("bear", "bearish", c);
            case "pm"           -> this::decide;
            default -> null;
        };
    }

    // ── Task implementations ─────────────────────────────────────

    private void collectData(FlowContext ctx, Node node) {
        String code = ctx.getAs("code");
        Market market = ctx.getAs("market");
        try {
            String name, dataCtx;
            if (market == Market.US) {
                var q = usQuote.fetch(code);
                name = q.name();
                var bars = usKLine.fetch(code);
                dataCtx = String.format("美股 %s (%s) 现价 %s K线 %d bars", name, code, q.curPrice(), bars.size());
                ctx.put("bars", bars);
            } else if (market == Market.HK) {
                var q = hkQuote.fetch(code);
                name = q.name();
                var bars = hkKLine.fetchHk(code, "1y");
                dataCtx = String.format("港股 %s (%s) 现价 %s K线 %d bars", name, code, q.curPrice(), bars.size());
                ctx.put("bars", bars);
            } else {
                StockQuote q = quoteService.snapshot(code);
                name = q.name();
                List<BaiduKLineClient.BaiduKLine> bars = baiduKLine.fetchRecent(code, 60);
                dataCtx = new StringBuilder()
                    .append("股票: ").append(name).append(" (").append(code).append(")\n")
                    .append("日期: ").append(LocalDate.now()).append("\n\n")
                    .append("现价: ").append(q.curPrice()).append("\n")
                    .append("PE(TTM): ").append(q.peTTM()).append("\n")
                    .append("PB: ").append(q.pb()).append("\n")
                    .append("总市值(亿): ").append(q.totalValue()).append("\n\n")
                    .append("最近60日K线(日期,开,高,低,收,量):\n")
                    .append(formatBars(bars)).toString();
                ctx.put("bars", bars);
            }
            ctx.put("name", name);
            ctx.put("dataContext", dataCtx);
            LOG.info("Collected data for {}: name={}", code, name);
        } catch (Exception e) {
            LOG.error("Data collection failed for {}", code, e);
            ctx.stop();
        }
    }

    private String buildContext(String name, String code, java.math.BigDecimal price, int barCount) {
        return String.format("股票: %s (%s)\n日期: %s\n现价: %s\nK线: %d bars", name, code, LocalDate.now(), price, barCount);
    }

    private void runAnalyst(String role, String prompt, FlowContext ctx) {
        try {
            JsonObject r = fastLlm.chatStructured(prompt, ctx.<String>getAs("dataContext"));
            ctx.put(role + "Summary", nv(r, "summary", "无分析"));
            ctx.put(role + "Sentiment", nv(r, "sentiment", "neutral"));
            LOG.info("{} analyst: sentiment={}", role, ctx.getAs(role + "Sentiment"));
        } catch (Exception e) {
            LOG.error("{} analyst failed", role, e);
            ctx.put(role + "Summary", "分析失败: " + e.getMessage());
            ctx.put(role + "Sentiment", "neutral");
        }
    }

    private void synthesize(FlowContext ctx, Node node) {
        String ctx2 = "技术面:\n" + ctx.<String>getAs("marketSummary")
            + "\n\n基本面:\n" + ctx.<String>getAs("fundamentalsSummary");
        try {
            JsonObject t = deepLlm.chatStructured(AnalystPrompt.RESEARCH_MANAGER, ctx2);
            ctx.put("thesis", nv(t, "thesis", ctx2));
        } catch (Exception e) {
            LOG.error("Manager failed", e);
            ctx.put("thesis", ctx2);
        }
    }

    private void runDebate(String role, String stance, FlowContext ctx) {
        String p = String.format(AnalystPrompt.DEBATE_PROMPT, role, stance, ctx.<String>getAs("thesis"), role);
        try {
            JsonObject r = fastLlm.chatStructured("Output valid JSON.", p);
            ctx.put(role + "Argument", nv(r, "argument", ""));
        } catch (Exception e) {
            LOG.error("{} debate failed", role, e);
            ctx.put(role + "Argument", role + "辩论失败");
        }
    }

    private void decide(FlowContext ctx, Node node) {
        String debate = "多方:\n" + ctx.<String>getAs("bullArgument") + "\n\n空方:\n" + ctx.<String>getAs("bearArgument");
        try {
            JsonObject d = deepLlm.chatStructured(AnalystPrompt.PORTFOLIO_MANAGER,
                ctx.<String>getAs("thesis") + "\n\n辩论:\n" + debate);
            ctx.put("decision", nv(d, "decision", "HOLD"));
            ctx.put("confidence", nv(d, "confidence", "50"));
            ctx.put("reasoning", nv(d, "reasoning", ""));
        } catch (Exception e) {
            LOG.error("PM failed", e);
            ctx.put("decision", "HOLD");
            ctx.put("confidence", "50");
            ctx.put("reasoning", "异常: " + e.getMessage());
        }
    }

    // ── Helpers ───────────────────────────────────────────────────

    private static String formatBars(List<BaiduKLineClient.BaiduKLine> bars) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(bars.size(), 60);
        for (int i = Math.max(0, bars.size() - n); i < bars.size(); i++) {
            var b = bars.get(i);
            sb.append(b.date()).append(",").append(b.open()).append(",").append(b.high())
              .append(",").append(b.low()).append(",").append(b.close()).append(",").append(b.volume());
            if (b.ma5() != null) sb.append(",MA5=").append(b.ma5());
            if (b.ma20() != null) sb.append(",MA20=").append(b.ma20());
            sb.append("\n");
        }
        return sb.toString();
    }

    private DiagnosisResult buildResult(String code, FlowContext ctx) {
        Decision dec = switch (ctx.<String>getOrDefault("decision", "HOLD")) {
            case "BUY" -> Decision.BUY; case "SELL" -> Decision.SELL; default -> Decision.HOLD;
        };
        return new DiagnosisResult(code, ctx.getAs("name"), LocalDate.now().toString(),
            dec, new BigDecimal(ctx.<String>getOrDefault("confidence", "50")),
            ctx.<String>getOrDefault("reasoning", ""),
            List.of(
                new AnalystReport("market", ctx.getAs("marketSummary"), ctx.getAs("marketSentiment")),
                new AnalystReport("fundamentals", ctx.getAs("fundamentalsSummary"), ctx.getAs("fundamentalsSentiment"))),
            "多方:\n" + ctx.<String>getAs("bullArgument") + "\n\n空方:\n" + ctx.<String>getAs("bearArgument"));
    }

    private static String nv(JsonObject obj, String key, String def) {
        if (obj == null) return def;
        String v = obj.getString(key);
        return v != null ? v : def;
    }
}
