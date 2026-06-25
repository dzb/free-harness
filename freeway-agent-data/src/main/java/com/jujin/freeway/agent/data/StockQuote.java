package com.jujin.freeway.agent.data;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Unified A-share real-time quote model across data sources.
 * Values may be null when unavailable from a specific source.
 */
public record StockQuote(
    String code, String name,
    BigDecimal curPrice, BigDecimal lastClose,
    BigDecimal open, BigDecimal high, BigDecimal low,
    long volume, BigDecimal amount,
    BigDecimal peTTM, BigDecimal pb,
    BigDecimal totalValue, BigDecimal circulateValue,
    double turnover,
    BigDecimal highLimit, BigDecimal lowLimit,
    Instant timestamp
) {
    public StockQuote {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("code required");
    }

    /** Price change relative to last close, or null if unavailable. */
    public BigDecimal change() {
        if (curPrice == null || lastClose == null) return null;
        return curPrice.subtract(lastClose);
    }

    /** Percentage change, or null if unavailable. */
    public BigDecimal changePct() {
        if (curPrice == null || lastClose == null || lastClose.signum() == 0) return null;
        return curPrice.subtract(lastClose).divide(lastClose, 4, java.math.RoundingMode.HALF_UP)
            .multiply(new BigDecimal("100"));
    }
}
