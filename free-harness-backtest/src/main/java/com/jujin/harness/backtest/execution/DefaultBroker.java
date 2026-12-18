package com.jujin.harness.backtest.execution;

import java.util.OptionalDouble;

/**
 * 默认 Broker — A 股规则（板块涨跌停 + 标准费率）。
 *
 * <p>镜像 BacktestPortfolio 的原有逻辑，作为可替换的默认实现。
 * 自定义 Broker 只需实现 {@link Broker} 接口即可替换。
 *
 * <p>2026-11-18 审计修正（P1-2③）：①印花税 0.1% → 0.05%（2023-08-28 起现行口径，
 * 与 AccountTradingService 一致）；②涨跌停按板块——主板 ±10%、创业板/科创板 ±20%、
 * 北交所 ±30%（此前全市场固定 ±10%，20%/30% 板块会在涨停位误判可买/可卖）；
 * ③前收按"最近一个有收盘价的交易日"回溯——旧实现 date-1 在周一/节假日取空，
 * 涨跌停检测静默失效。残余近似：ST ±5% 需股票名称信息（快照不含），未处理。
 */
public record DefaultBroker(
    double stampTax,     // 印花税（默认 0.05%，2023-08-28 起，仅卖出）
    double commission,   // 佣金率（默认 0.025%）
    double slippage,     // 滑点（默认 0.1%）
    double transferFee,  // 过户费（默认 0.001% = 0.00001，双向）
    double minCommission // 最低佣金（默认 5 元；3 参旧构造为 0 兼容）
) implements Broker {

    public static final double DEFAULT_STAMP_TAX = 0.0005;
    public static final double DEFAULT_COMMISSION = 0.00025;
    public static final double DEFAULT_SLIPPAGE = 0.001;
    public static final double DEFAULT_TRANSFER_FEE = 0.00001;
    public static final double DEFAULT_MIN_COMMISSION = 5.0;

    /** 旧 3 参构造：新增字段为 0（测试零费用兼容）；默认生产请用无参/standard()。 */
    public DefaultBroker(double stampTax, double commission, double slippage) {
        this(stampTax, commission, slippage, 0.0, 0.0);
    }

    /** 4 参：显式最低佣金，过户费为 0。 */
    public DefaultBroker(double stampTax, double commission, double slippage, double minCommission) {
        this(stampTax, commission, slippage, 0.0, minCommission);
    }

    public DefaultBroker() {
        this(DEFAULT_STAMP_TAX, DEFAULT_COMMISSION, DEFAULT_SLIPPAGE,
            DEFAULT_TRANSFER_FEE, DEFAULT_MIN_COMMISSION);
    }

    public static DefaultBroker standard() { return new DefaultBroker(); }



    // ═══════════════════════════════════════════════════════════════
    // Broker interface
    // ═══════════════════════════════════════════════════════════════

    @Override
    public boolean isBuyable(String code, MarketSnapshot snapshot) {
        return isBuyableAt(code, snapshot.price(code), snapshot);
    }

    @Override
    public boolean isSellable(Position position, MarketSnapshot snapshot) {
        return isSellableAt(position, snapshot.price(position.code()), snapshot);
    }

    @Override
    public boolean isBuyableAt(String code, double fillPrice, MarketSnapshot snapshot) {
        if (snapshot.isSuspended(code)) return false;
        if (fillPrice <= 0) return false;
        if (isLimitUp(code, fillPrice, snapshot)) return false;
        return true;
    }

    @Override
    public boolean isSellableAt(Position position, double fillPrice, MarketSnapshot snapshot) {
        String code = position.code();
        if (snapshot.isSuspended(code)) return false;
        // T+1 检查
        if (snapshot.date().isBefore(position.availableDate())) return false;
        if (fillPrice <= 0) return false;
        if (isLimitDown(code, fillPrice, snapshot)) return false;
        return true;
    }

    private double commissionFee(double amount) {
        if (commission == 0.0 && minCommission == 0.0) return 0.0;
        return Math.max(amount * commission, minCommission);
    }

    /** 买入费用 = 佣金(含最低5元) + 过户费 + 滑点；invest<=0 返回 0。 */
    @Override
    public double buyFee(double investment) {
        if (investment <= 0) return 0.0;
        return commissionFee(investment) + investment * transferFee + investment * slippage;
    }

    /** 卖出费用 = 印花税(仅卖) + 佣金(含最低5元) + 过户费 + 滑点；proceeds<=0 返回 0。 */
    @Override
    public double sellFee(double proceeds) {
        if (proceeds <= 0) return 0.0;
        return proceeds * stampTax + commissionFee(proceeds)
            + proceeds * transferFee + proceeds * slippage;
    }

    // 残余模型边界（known-debt）：ST ±5% 需名称信息；成交量/参与率/部分成交未建模。

    // ═══════════════════════════════════════════════════════════════
    // 涨跌停检测（板块感知；前收回溯至最近交易日）
    // ═══════════════════════════════════════════════════════════════

    /** 板块涨跌停幅度（近似：无名称信息，ST ±5% 不处理）。 */
    private static double limitPct(String code) {
        if (code == null || code.length() != 6) return 0.10;
        if (code.startsWith("688") || code.startsWith("689")          // 科创板
            || code.startsWith("300") || code.startsWith("301")       // 创业板
            || code.startsWith("302")) return 0.20;
        if (code.startsWith("43") || code.startsWith("83")            // 北交所
            || code.startsWith("87") || code.startsWith("88")
            || code.startsWith("920")) return 0.30;
        return 0.10;                                                  // 主板
    }

    /** 最近一个有收盘价的交易日（date-1 在周一/节假日为空——固定回溯 1 天会让涨跌停检测失效）。 */
    private static OptionalDouble prevClose(String code, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return OptionalDouble.empty();
        for (int i = 1; i <= 14; i++) {
            var prev = snapshot.fallback().closingPrice(code, snapshot.market(),
                snapshot.date().minusDays(i));
            if (prev.isPresent() && prev.getAsDouble() > 0) return prev;
        }
        return OptionalDouble.empty();
    }

    private boolean isLimitUp(String code, double price, MarketSnapshot snapshot) {
        var prev = prevClose(code, snapshot);
        if (prev.isEmpty()) return false;
        double pct = limitPct(code);
        double limitPrice = Math.round(prev.getAsDouble() * (1 + pct) * 100) / 100.0;
        return price >= limitPrice - 0.001;
    }

    private boolean isLimitDown(String code, double price, MarketSnapshot snapshot) {
        var prev = prevClose(code, snapshot);
        if (prev.isEmpty()) return false;
        double pct = limitPct(code);
        double limitPrice = Math.round(prev.getAsDouble() * (1 - pct) * 100) / 100.0;
        return price <= limitPrice + 0.001;
    }
}
