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
    BigDecimal totalEquity,
    /** 版本来源公告日（旧数据/最新表行可为空，回退 publishDate）。 */
    LocalDate visibleDate,
    /** 系统首次观测到该修订的日期；旧数据回退 visibleDate。 */
    LocalDate observedDate
) {
    /** 兼容 17 参构造（无 visible_date 来源时回退公告日）。 */
    public FinDataEntity(String code, LocalDate reportDate, LocalDate publishDate,
                         BigDecimal revenue, BigDecimal netProfit, BigDecimal roe, BigDecimal eps,
                         BigDecimal bps, BigDecimal grossMargin, BigDecimal netMargin,
                         BigDecimal debtRatio, BigDecimal currentRatio, BigDecimal revenueYoy,
                         BigDecimal profitYoy, BigDecimal opCfPs, BigDecimal totalAssets,
                         BigDecimal totalEquity) {
        this(code, reportDate, publishDate, revenue, netProfit, roe, eps, bps,
            grossMargin, netMargin, debtRatio, currentRatio, revenueYoy, profitYoy,
            opCfPs, totalAssets, totalEquity, publishDate, publishDate);
    }

    /** 兼容 18 参构造（无 observed_date 来源时回退 visibleDate）。 */
    public FinDataEntity(String code, LocalDate reportDate, LocalDate publishDate,
                         BigDecimal revenue, BigDecimal netProfit, BigDecimal roe, BigDecimal eps,
                         BigDecimal bps, BigDecimal grossMargin, BigDecimal netMargin,
                         BigDecimal debtRatio, BigDecimal currentRatio, BigDecimal revenueYoy,
                         BigDecimal profitYoy, BigDecimal opCfPs, BigDecimal totalAssets,
                         BigDecimal totalEquity, LocalDate visibleDate) {
        this(code, reportDate, publishDate, revenue, netProfit, roe, eps, bps,
            grossMargin, netMargin, debtRatio, currentRatio, revenueYoy, profitYoy,
            opCfPs, totalAssets, totalEquity, visibleDate, visibleDate);
    }
}
