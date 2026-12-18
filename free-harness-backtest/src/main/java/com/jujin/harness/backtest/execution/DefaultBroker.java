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
    double stampTax,     // 印花税（standard 历史模式：sell 2023-08-28 前 0.1%，之后 0.05%）
    double commission,   // 佣金率（默认 0.025%）
    double slippage,     // 滑点（默认 0.1%）
    double transferFee,  // 过户费（默认 0.001% = 0.00001，双向）
    double minCommission,// 最低佣金（默认 5 元；3 参旧构造为 0 兼容）
    double maxParticipation, // 参与率上限（standard 0.10；旧显式构造 1.0）
    boolean historicalFees   // standard/历史模式按日期取印花税；显式费率构造固定
) implements Broker {

    public static final double DEFAULT_STAMP_TAX = 0.0005;
    public static final double DEFAULT_COMMISSION = 0.00025;
    public static final double DEFAULT_SLIPPAGE = 0.001;
    public static final double DEFAULT_TRANSFER_FEE = 0.00001;
    public static final double DEFAULT_MIN_COMMISSION = 5.0;
    public static final double DEFAULT_MAX_PARTICIPATION = 0.10;

    /** 旧 3 参构造：新增字段为 0，参与率 1.0（测试零费用兼容）；默认生产用无参/standard()。 */
    public DefaultBroker(double stampTax, double commission, double slippage) {
        this(stampTax, commission, slippage, 0.0, 0.0, 1.0, false);
    }

    /** 4 参：显式最低佣金，过户费为 0，参与率 1.0。 */
    public DefaultBroker(double stampTax, double commission, double slippage, double minCommission) {
        this(stampTax, commission, slippage, 0.0, minCommission, 1.0, false);
    }

    /** 5 参兼容构造：参与率 1.0，固定印花税。 */
    public DefaultBroker(double stampTax, double commission, double slippage,
                         double transferFee, double minCommission) {
        this(stampTax, commission, slippage, transferFee, minCommission, 1.0, false);
    }

    /** 6 参：显式历史费率模式 + 参与率。 */
    public DefaultBroker(double stampTax, double commission, double slippage,
                         double transferFee, double minCommission, double maxParticipation) {
        this(stampTax, commission, slippage, transferFee, minCommission, maxParticipation, true);
    }

    public DefaultBroker() {
        this(DEFAULT_STAMP_TAX, DEFAULT_COMMISSION, DEFAULT_SLIPPAGE,
            DEFAULT_TRANSFER_FEE, DEFAULT_MIN_COMMISSION, DEFAULT_MAX_PARTICIPATION, true);
    }

    public static DefaultBroker standard() { return new DefaultBroker(); }

    public DefaultBroker withMaxParticipation(double p) {
        return new DefaultBroker(stampTax, commission, slippage, transferFee, minCommission,
            p, historicalFees);
    }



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
    public double maxParticipation() { return maxParticipation; }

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

    @Override
    public double buyFee(double investment, java.time.LocalDate date) {
        if (!historicalFees || investment <= 0) return buyFee(investment);
        double stamp = date != null && date.isBefore(java.time.LocalDate.of(2008, 9, 19))
            ? investment * 0.001 : 0.0; // 2008-09-19 起买入免征印花税
        return commissionFee(investment) + investment * transferFee + investment * slippage
            + stamp;
    }

    @Override
    public double sellFee(double proceeds, java.time.LocalDate date) {
        if (!historicalFees) return sellFee(proceeds);
        if (proceeds <= 0) return 0.0;
        double rate = date != null && date.isBefore(java.time.LocalDate.of(2023, 8, 28))
            ? 0.001 : 0.0005; // 2023-08-28 起卖出印花税 0.1%→0.05%
        return proceeds * rate + commissionFee(proceeds)
            + proceeds * transferFee + proceeds * slippage;
    }

    // ST ±5%（仅主板，需快照 fallback 提供名称）、参与率与部分成交由 BacktestPortfolio 实现；
    // 新股无涨跌幅豁免待真实上市日数据源（isNewListing 默认保守关闭）。

    // ═══════════════════════════════════════════════════════════════
    // 涨跌停检测（板块感知；前收回溯至最近交易日）
    // ═══════════════════════════════════════════════════════════════

    /** 板块基础涨跌停幅度：主板 10%、创业/科创 20%、北交所 30%。 */
    private static double baseLimitPct(String code) {
        if (code == null || code.length() != 6) return 0.10;
        if (code.startsWith("688") || code.startsWith("689")
            || code.startsWith("300") || code.startsWith("301")
            || code.startsWith("302")) return 0.20;
        if (code.startsWith("43") || code.startsWith("83")
            || code.startsWith("87") || code.startsWith("88")
            || code.startsWith("920")) return 0.30;
        return 0.10;
    }

    /** 涨跌停幅度：仅主板 ST ±5%；创业/科创 ST 仍 20%、北交所 ST 仍 30%。 */
    private double limitPct(String code, MarketSnapshot snapshot) {
        double base = baseLimitPct(code);
        if (base == 0.10 && snapshot != null && snapshot.fallback() != null) {
            String name = snapshot.fallback().stockName(code, snapshot.market(), snapshot.date());
            if (name != null && com.jujin.harness.market.service.UniverseFilter.isStStock(name)) {
                return 0.05;
            }
        }
        return base;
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
        if (snapshot.fallback() != null
                && snapshot.fallback().isNewListing(code, snapshot.market(), snapshot.date())) {
            return false; // 新股上市前 5 个交易日无涨跌幅限制
        }
        var prev = prevClose(code, snapshot);
        if (prev.isEmpty()) return false;
        double pct = limitPct(code, snapshot);
        double limitPrice = Math.round(prev.getAsDouble() * (1 + pct) * 100) / 100.0;
        return price >= limitPrice - 0.001;
    }

    private boolean isLimitDown(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() != null
                && snapshot.fallback().isNewListing(code, snapshot.market(), snapshot.date())) {
            return false;
        }
        var prev = prevClose(code, snapshot);
        if (prev.isEmpty()) return false;
        double pct = limitPct(code, snapshot);
        double limitPrice = Math.round(prev.getAsDouble() * (1 - pct) * 100) / 100.0;
        return price <= limitPrice + 0.001;
    }
}
