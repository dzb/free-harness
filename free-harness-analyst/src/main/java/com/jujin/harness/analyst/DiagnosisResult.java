package com.jujin.harness.analyst;

import com.jujin.harness.data.StockInfo;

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
    BigDecimal position,        // 0-100, percentage of portfolio
    // ── StockInfo metadata ────────────────────────────
    StockInfo stockInfo,        // 股票分类元数据（交易所/板块/行业/概念），可选
    // ── PM decision detail (auditability of the final call) ──
    String keyFactor,           // 决定判断的唯一最关键因素
    String dissentRuling,       // 对中立裁判指出分歧的裁决
    String invalidation,        // 何种可观测情况出现则本判断失效
    String confidenceBasis      // 置信度锚点说明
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
        String sentiment,
        int confidence
    ) {}
}
