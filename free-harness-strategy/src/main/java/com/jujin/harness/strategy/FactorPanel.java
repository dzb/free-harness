package com.jujin.harness.strategy;

import java.time.LocalDate;
import java.util.Map;

/**
 * 因子面板 — 某个交易日的全市场稳定因子与门禁快照。
 *
 * <p>面板只存"只依赖 (asOf, K线, 财报)"的稳定因子；新闻/资金流/板块等瞬时因子
 * 在评分时现算（见 {@link FactorEngine#applyTransient}）。这样数据回填不会让
 * 面板的正确性依赖缓存永不更新。
 *
 * <p>键：{@code (FACTOR_PANEL_VERSION, publishLagDays, asOf, dataRevision)}。
 * 策略权重不参与键——调权只作废分数缓存，面板仍可复用。
 */
public record FactorPanel(
    String version,
    int publishLagDays,
    LocalDate asOf,
    String dataRevision,
    Map<String, Row> rows,
    String universeFingerprint
) {
    /** 兼容旧 5 参构造（无 universe 指纹，legacy 空）。 */
    public FactorPanel(String version, int publishLagDays, LocalDate asOf, String dataRevision,
                       Map<String, Row> rows) {
        this(version, publishLagDays, asOf, dataRevision, rows, "");
    }

    /** 一只股票的稳定因子 + 门禁快照。 */
    public record Row(
        String code,
        Map<Factor, Double> factors,
        boolean liquid,
        boolean st,
        boolean bse,
        boolean valueGatePass,
        boolean momentumGatePass,
        boolean hasStockChg20,
        double stockChg20,
        LocalDate stockChg20Start,  // 20 日动量窗口起始交易日（板块超额同窗口用）
        String growthReason         // 成长因子不可用原因（空=可用）
    ) {
        /** 兼容旧 9 参构造（无窗口起点）。 */
        public Row(String code, Map<Factor, Double> factors, boolean liquid, boolean st,
                   boolean bse, boolean valueGatePass, boolean momentumGatePass,
                   boolean hasStockChg20, double stockChg20) {
            this(code, factors, liquid, st, bse, valueGatePass, momentumGatePass,
                hasStockChg20, stockChg20, null, "");
        }

        /** 兼容 10 参构造（无成长原因）。 */
        public Row(String code, Map<Factor, Double> factors, boolean liquid, boolean st,
                   boolean bse, boolean valueGatePass, boolean momentumGatePass,
                   boolean hasStockChg20, double stockChg20, LocalDate stockChg20Start) {
            this(code, factors, liquid, st, bse, valueGatePass, momentumGatePass,
                hasStockChg20, stockChg20, stockChg20Start, "");
        }
    }

    public FactorPanel {
        rows = Map.copyOf(rows);
    }

    public int size() { return rows.size(); }
}
