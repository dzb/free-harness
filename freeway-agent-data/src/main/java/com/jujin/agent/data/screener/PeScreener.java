package com.jujin.agent.data.screener;

import com.jujin.agent.data.GlobalQuote;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Screener for low PE stocks (value investing). */
public final class PeScreener implements StockScreener {

    private final BigDecimal maxPE;

    public PeScreener() { this(new BigDecimal("30")); }
    public PeScreener(BigDecimal maxPE) { this.maxPE = maxPE; }

    @Override public String name() { return "低PE筛选 (PE<" + maxPE + ")"; }

    @Override
    public List<ScoringSignal> screen(List<GlobalQuote> quotes) {
        List<ScoringSignal> results = new ArrayList<>();
        for (var q : quotes) {
            if (q.pe() != null && q.pe().compareTo(maxPE) < 0 && q.pe().signum() > 0) {
                int score = 100 - q.pe().multiply(BigDecimal.TEN).intValue();
                results.add(new ScoringSignal(q.code(), name(), BigDecimal.valueOf(Math.max(10, score)),
                    "PE=" + q.pe().setScale(1, RoundingMode.HALF_UP)
                    + " (低于" + maxPE + ")", LocalDate.now()));
            }
        }
        return results;
    }
}
