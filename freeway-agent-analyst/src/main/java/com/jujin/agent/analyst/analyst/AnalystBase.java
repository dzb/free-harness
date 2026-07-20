package com.jujin.agent.analyst.analyst;

import com.jujin.agent.analyst.KEY;
import com.jujin.agent.analyst.NodeOutput;
import com.jujin.agent.analyst.DiagnosisMemory;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.spi.DataSpec;
import com.jujin.agent.data.store.DataSession;
import com.jujin.agent.data.store.LocalDataStore;
import java.util.List;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Template-method base for analyst implementations.
 *
 * <p>Subclasses implement only the hook methods:
 * {@link #buildContext}, {@link #callLlm}, {@link #prompt}, {@link #failMessage}.
 * The analyze() skeleton (timing, ctx extraction, memory, error handling,
 * NodeOutput.put) is handled here.
 */
public abstract class AnalystBase implements Analyst {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystBase.class);

    protected final LlmClient fastLlm;
    protected final DiagnosisMemory memory;
    protected String mySummary;
    protected String mySentiment;
    protected int myConfidence = 50;
    protected DataSession currentSession;
    protected LocalDataStore currentStore;
    protected String currentInvestStyle;

    protected AnalystBase(LlmClient fastLlm, DiagnosisMemory memory) {
        this.fastLlm = fastLlm;
        this.memory = memory;
    }

    @Override public String summary()  { return mySummary; }
    @Override public String sentiment() { return mySentiment; }
    /** Analyst's self-assessed confidence (0-100). */
    public int confidence() { return myConfidence; }

    /* ── Template method ────────────────────────────────────── */

    @Override
    public void analyze(FlowContext ctx) {
        long t0 = System.currentTimeMillis();
        String code  = ctx.getAs(KEY.CODE);
        String name  = ctx.<String>getAs(KEY.NAME);
        Market market = ctx.getAs(KEY.MARKET);
        this.currentSession = ctx.<DataSession>getAs(KEY.DATA_SESSION);
        this.currentStore = ctx.<LocalDataStore>getAs(KEY.DATA_STORE);
        this.currentInvestStyle = ctx.<String>getOrDefault(KEY.INVEST_STYLE_ID, "value");
        LOG.info("{} analyst starting for {}", label(), code);

        if (!supportsMarket(market)) {
            this.mySentiment = "neutral";
            this.mySummary = skipMessage(market);
            NodeOutput.put(ctx, this);
            ctx.put(KEY.error(node()), "跳过");
            return;
        }

        String context = buildContext(ctx, code, name, market);
        if (memory != null) {
            String hist = memory.getAnalystContextForPrompt(code, node());
            if (!hist.isBlank())
                context = hist + "\n\n---\n\n" + context;
        }

        JsonObject r = (maxAttempts() > 1)
            ? callLlmWithRetry(context, name, market)
            : callLlmOnce(context, name, market);

        if (r != null) {
            this.mySentiment = NodeOutput.nv(r, KEY.LLM_SENTIMENT, "neutral");
            this.mySummary  = NodeOutput.nv(r, KEY.LLM_SUMMARY, "无分析");
            try {
                Object c = r.get(KEY.LLM_CONFIDENCE);
                if (c != null) this.myConfidence = Integer.parseInt(c.toString());
            } catch (NumberFormatException ignored) {}
        } else {
            this.mySentiment = "neutral";
            this.mySummary  = failMessage();
            this.myConfidence = 0;
            ctx.put(KEY.error(node()), "retry exhausted");
        }
        NodeOutput.put(ctx, this);
        LOG.info("{} analyst done for {} ({} ms)", label(), code, System.currentTimeMillis() - t0);
    }

    private JsonObject callLlmOnce(String context, String name, Market market) {
        try {
            return callLlm(context, name, market);
        } catch (Exception e) {
            LOG.warn("{} analysis failed: {}", label(), e.getMessage());
            return null;
        }
    }

    private JsonObject callLlmWithRetry(String context, String name, Market market) {
        int attempts = maxAttempts();
        for (int a = 0; a < attempts; a++) {
            try {
                return callLlm(context, name, market);
            } catch (Exception e) {
                if (a == 0)
                    LOG.warn("{} retrying: {}", label(), e.getMessage());
                else
                    LOG.error("{} failed after {} attempts", label(), attempts, e);
            }
        }
        return null;
    }

    /* ── Hook methods ───────────────────────────────────────── */

    /** Build the LLM context string from raw ctx data. */
    protected abstract String buildContext(FlowContext ctx, String code, String name, Market market);

    /** Execute the LLM call and return the parsed JSON response. */
    protected abstract JsonObject callLlm(String context, String name, Market market) throws Exception;

    /** Prompt template for this analyst. */
    protected abstract String prompt(Market m);

    /** Fallback message when LLM call fails. */
    protected abstract String failMessage();

    /** Whether this analyst supports a given market (default true). */
    protected boolean supportsMarket(Market m) { return true; }

    /** Message when the market is not supported. */
    protected String skipMessage(Market m) { return ""; }

    /** Max LLM call attempts (default 1 — single try). */
    protected int maxAttempts() { return 1; }

    /**
     * Declare data requirements for this analyst.
     * Each DataSpec describes what topic, how fresh, and minimum items needed.
     * Override in subclasses to declare per-analyst data contracts.
     * Default: empty (no additional data requirements).
     */
    protected List<DataSpec> dataSpecs() { return List.of(); }

    // ── Shared utilities for subclasses ────────────────────────

    /**
     * Filter data items by stockCode, rejecting items that belong to a different stock.
     * Items with null/blank stockCode are allowed through (legacy data, no identity).
     * Logs a warning for each cross-stock item filtered out.
     */
    protected static List<DataItem> filterByCode(List<DataItem> items, String code) {
        if (items == null || items.isEmpty()) return List.of();
        if (code == null) return items; // no filter possible
        return items.stream().filter(item -> {
            String sc = item.stockCode();
            if (sc == null || sc.isBlank()) return true; // legacy — let through
            boolean match = sc.equals(code);
            if (!match)
                LOG.warn("Cross-stock data filtered: item for {} in diagnosis of {}", sc, code);
            return match;
        }).toList();
    }

    /**
     * Prepend a stock identity anchor to the prompt context so the LLM knows
     * exactly which stock the data belongs to.
     */
    protected static String anchor(String name, String code) {
        if (name == null || name.isBlank()) return "";
        return "分析对象: " + name + (code != null ? "(" + code + ")" : "") + "\n\n";
    }

    /**
     * 增强版 anchor — 注入 StockInfo 分类元数据（行业/板块/概念）。
     *
     * <p>LLM 不仅知道分析的是哪只股票，还能直接获得行业归属、交易板块和概念标签，
     * 无需从非结构化新闻中推断。生成格式：
     * <pre>
     * 分析对象: 贵州茅台(600519)
     * 行业: 白酒 | 上交所主板 | 地区: 贵州
     * 概念: 国企改革, 大消费, MSCI概念
     * </pre>
     */
    protected static String anchor(com.jujin.agent.data.StockIdentity identity,
                                   com.jujin.agent.data.StockInfo info) {
        if (identity == null || identity.name() == null || identity.name().isBlank()) return "";
        var sb = new StringBuilder("分析对象: ")
            .append(identity.name()).append("(").append(identity.code()).append(")");
        if (info != null) {
            boolean hasIndustry = info.industry() != null && !info.industry().isBlank();
            sb.append("\n行业: ").append(hasIndustry ? info.industry() : "未知");
            sb.append(" | ").append(info.board().label());
            if (!info.area().isBlank())
                sb.append(" | 地区: ").append(info.area());
            if (!info.conceptTags().isEmpty())
                sb.append("\n概念: ").append(String.join(", ", info.conceptTags()));
        }
        return sb.append("\n\n").toString();
    }
}
