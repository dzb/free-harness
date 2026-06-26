package com.jujin.freeway.agent.data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Common interface for a single OHLCV K-line bar across all data sources. */
public interface KLineBar {
    LocalDate date();
    BigDecimal open();
    BigDecimal high();
    BigDecimal low();
    BigDecimal close();
    long volume();

    /** Amount/turnover in native currency; returns BigDecimal.ZERO if unavailable. */
    default BigDecimal amount() { return BigDecimal.ZERO; }
}
