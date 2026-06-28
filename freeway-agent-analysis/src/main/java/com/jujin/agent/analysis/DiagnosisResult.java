package com.jujin.agent.analysis;

import java.math.BigDecimal;
import java.util.List;
import java.math.BigDecimal;
import java.util.List;

/** Structured output from the diagnosis pipeline. */
public record DiagnosisResult(
    String ticker,
    String tickerName,
    String date,
    Decision decision,
    BigDecimal confidence,
    String reasoning,
    List<AnalystReport> analystReports,
    String debateSummary,
    // ── Phase 2: Investment plan + Trader ──────────────
    String investmentPlan,
    String tradingPlan,
    // ── Phase 3: Risk debate ──────────────────────────
    String riskDebateSummary,
    // ── Phase 4: Position sizing ──────────────────────
    BigDecimal position         // 0-100, percentage of portfolio
) {
    public DiagnosisResult {
        if (position == null) position = BigDecimal.ZERO;
        if (confidence == null) confidence = BigDecimal.ZERO;
    }

    /** 5-tier rating matching TradingAgents-astock's PortfolioRating. */
    public enum Decision {
        BUY,
        OVERWEIGHT,
        HOLD,
        UNDERWEIGHT,
        SELL,
    }

    public record AnalystReport(
        String role,
        String summary,
        String sentiment
    ) {}
}
