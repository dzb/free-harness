package com.jujin.agent.data.screener;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Unified scoring output from any screener.
 * All screeners produce this type so they can be combined, sorted, and weighted.
 */
public record ScoringSignal(
    String code,
    String screenerName,
    BigDecimal score,        // 0-100, higher = stronger match
    String reason,           // human-readable explanation
    LocalDate signalDate
) {
    public ScoringSignal {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("code required");
        if (screenerName == null || screenerName.isBlank()) throw new IllegalArgumentException("screenerName required");
        if (score == null) score = BigDecimal.ZERO;
    }
}
