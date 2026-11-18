package com.jujin.harness.market;
import com.jujin.harness.market.ability.QuotesAbility;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

/**
 * A 股行情模型（港股/美股字段保留但不再有来源）。
 * Fields absent from a given market/source are null.
 */
public record StockQuote(
    String code,
    String name,
    Market market,

    // ── Price ─────────────────────────────────────────
    BigDecimal curPrice,
    BigDecimal lastClose,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,

    // ── Volume ────────────────────────────────────────
    long volume,
    BigDecimal amount,       // turnover in native currency

    // ── Valuation (nullable — source-dependent) ──────
    BigDecimal pe,           // PE ratio (static, based on last annual report)
    BigDecimal peTtm,        // PE ratio (TTM, trailing 12 months)
    BigDecimal pb,           // Price-to-book
    BigDecimal marketCap,    // Total market cap in native currency (亿 for CN/HK, 亿USD for US)
    BigDecimal eps,          // Earnings per share
    BigDecimal dividendYield, // Dividend yield (percentage)

    // ── 52-week range ─────────────────────────────────
    BigDecimal high52w,
    BigDecimal low52w,

    // ── A-share specific ──────────────────────────────
    BigDecimal totalValue,      // 总市值(亿)
    BigDecimal circulateValue,  // 流通市值(亿)
    double turnover,            // 换手率(%)
    BigDecimal highLimit,       // 涨停价
    BigDecimal lowLimit,        // 跌停价

    // ── Change ────────────────────────────────────────
    BigDecimal changePct,       // 涨跌幅(%) — computed or source-provided

    // ── Metadata ──────────────────────────────────────
    Instant timestamp,
    String source               // "sina", "tencent", "eastmoney"
) {
    public StockQuote {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("code required");
        if (market == null) throw new IllegalArgumentException("market required");
    }


    /**
     * 紧凑 LLM 文本（轮次 2 去重：此前 TencentQuoteAdapter.format 单份实现；
     * QuotesAbility.get_quote 是工具面超集渲染，字段更多，两者同职责分档——
     * 数据源适配器用紧凑版，工具面用超集）。
     */
    public String toLlmCompactText() {
        var sb = new StringBuilder();
        sb.append(name()).append(" (").append(code()).append(") ")
          .append(curPrice()).append(" ").append(market().name()).append("\n");
        if (changePctComputed() != null) sb.append("涨跌: ").append(changePctComputed()).append("%\n");
        if (pe() != null) sb.append("PE: ").append(pe()).append("\n");
        if (pb() != null) sb.append("PB: ").append(pb()).append("\n");
        if (marketCap() != null) sb.append("市值: ").append(marketCap()).append("\n");
        if (high52w() != null) sb.append("52周: ").append(low52w()).append("-").append(high52w()).append("\n");
        return sb.toString();
    }

    /** Compute changePct if not provided by source. */
    public BigDecimal changePctComputed() {
        if (changePct != null) return changePct;
        if (curPrice == null || lastClose == null || lastClose.signum() == 0) return null;
        return curPrice.subtract(lastClose)
            .divide(lastClose, 4, RoundingMode.HALF_UP)
            .multiply(new BigDecimal("100"));
    }

    // ── Builder for incremental construction ──────────

    /** 使用 StockIdentity 创建 Builder。 */
    public static Builder builder(StockIdentity stock) {
        return new Builder(stock.code(), stock.market()).name(stock.name());
    }

    public static final class Builder {
        private final String code;
        private final Market market;
        private String name;
        private BigDecimal curPrice, lastClose, open, high, low;
        private long volume;
        private BigDecimal amount, pe, peTtm, pb, marketCap, eps, dividendYield;
        private BigDecimal high52w, low52w, totalValue, circulateValue;
        private double turnover;
        private BigDecimal highLimit, lowLimit, changePct;
        private Instant timestamp = Instant.now();
        private String source;

        Builder(String code, Market market) { this.code = code; this.market = market; }

        public Builder name(String v)              { name = v; return this; }
        public Builder curPrice(BigDecimal v)      { curPrice = v; return this; }
        public Builder lastClose(BigDecimal v)     { lastClose = v; return this; }
        public Builder open(BigDecimal v)          { open = v; return this; }
        public Builder high(BigDecimal v)          { high = v; return this; }
        public Builder low(BigDecimal v)           { low = v; return this; }
        public Builder volume(long v)              { volume = v; return this; }
        public Builder amount(BigDecimal v)        { amount = v; return this; }
        public Builder pe(BigDecimal v)            { pe = v; return this; }
        public Builder peTtm(BigDecimal v)         { peTtm = v; return this; }
        public Builder pb(BigDecimal v)            { pb = v; return this; }
        public Builder marketCap(BigDecimal v)     { marketCap = v; return this; }
        public Builder eps(BigDecimal v)           { eps = v; return this; }
        public Builder dividendYield(BigDecimal v) { dividendYield = v; return this; }
        public Builder high52w(BigDecimal v)       { high52w = v; return this; }
        public Builder low52w(BigDecimal v)        { low52w = v; return this; }
        public Builder totalValue(BigDecimal v)    { totalValue = v; return this; }
        public Builder circulateValue(BigDecimal v) { circulateValue = v; return this; }
        public Builder turnover(double v)          { turnover = v; return this; }
        public Builder highLimit(BigDecimal v)     { highLimit = v; return this; }
        public Builder lowLimit(BigDecimal v)      { lowLimit = v; return this; }
        public Builder changePct(BigDecimal v)     { changePct = v; return this; }
        public Builder timestamp(Instant v)        { timestamp = v; return this; }
        public Builder source(String v)            { source = v; return this; }

        public StockQuote build() {
            return new StockQuote(code, name, market, curPrice, lastClose, open, high, low,
                volume, amount, pe, peTtm, pb, marketCap, eps, dividendYield, high52w, low52w,
                totalValue, circulateValue, turnover, highLimit, lowLimit, changePct, timestamp, source);
        }
    }
}
