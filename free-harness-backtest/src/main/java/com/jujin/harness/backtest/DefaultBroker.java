package com.jujin.harness.backtest;

import com.jujin.harness.market.Market;

/**
 * 默认 Broker — A 股规则（±10% 涨跌停 + 标准费率）。
 *
 * <p>镜像 PortfolioManager 的原有逻辑，作为可替换的默认实现。
 * 自定义 Broker 只需实现 {@link Broker} 接口即可替换。
 */
public record DefaultBroker(
    double stampTax,     // 印花税（默认 0.1%）
    double commission,   // 佣金率（默认 0.025%）
    double slippage      // 滑点（默认 0.1%）
) implements Broker {

    public static final double DEFAULT_STAMP_TAX = 0.001;
    public static final double DEFAULT_COMMISSION = 0.00025;
    public static final double DEFAULT_SLIPPAGE = 0.001;

    public DefaultBroker() {
        this(DEFAULT_STAMP_TAX, DEFAULT_COMMISSION, DEFAULT_SLIPPAGE);
    }

    public static DefaultBroker standard() { return new DefaultBroker(); }
    public static DefaultBroker momentum() { return new DefaultBroker(); }

    public static DefaultBroker value() {
        return new DefaultBroker(DEFAULT_STAMP_TAX, DEFAULT_COMMISSION * 0.5, DEFAULT_SLIPPAGE * 0.8);
    }

    public static DefaultBroker garp() { return new DefaultBroker(); }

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

    @Override
    public double buyFee(double investment) {
        return investment * (commission + slippage);
    }

    @Override
    public double sellFee(double proceeds) {
        return proceeds * (stampTax + commission + slippage);
    }

    // ═══════════════════════════════════════════════════════════════
    // 涨跌停检测（A 股 ±10%，近似）
    // ═══════════════════════════════════════════════════════════════

    private boolean isLimitUp(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(),
            snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPrice = Math.round(prev.getAsDouble() * 1.10 * 100) / 100.0;
        return price >= limitPrice - 0.001;
    }

    private boolean isLimitDown(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(),
            snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPrice = Math.round(prev.getAsDouble() * 0.90 * 100) / 100.0;
        return price <= limitPrice + 0.001;
    }
}
