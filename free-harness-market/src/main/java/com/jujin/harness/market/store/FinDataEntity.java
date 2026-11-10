package com.jujin.harness.market.store;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * A single quarterly financial data point — mapped to {@code fin_data} table
 * by Freeway ORM (record constructor matching column names via snake_case → camelCase).
 */
public record FinDataEntity(
    String code,
    LocalDate reportDate,
    LocalDate publishDate,
    BigDecimal revenue,
    BigDecimal netProfit,
    BigDecimal roe,
    BigDecimal eps,
    BigDecimal bps,
    BigDecimal grossMargin,
    BigDecimal netMargin,
    BigDecimal debtRatio,
    BigDecimal currentRatio,
    BigDecimal revenueYoy,
    BigDecimal profitYoy,
    BigDecimal opCfPs,
    BigDecimal totalAssets,
    BigDecimal totalEquity
) {}
