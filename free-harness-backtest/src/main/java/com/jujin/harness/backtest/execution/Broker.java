package com.jujin.harness.backtest.execution;

/**
 * 可插拔 Broker — 订单执行规则（涨跌停判定、费用计算、滑点模型）。
 *
 * <p>灵感来自 Backtrader 的 Broker 模型：策略只表达买卖意图，
 * Broker 决定能否成交、以什么价格成交、扣多少费用。
 *
 * <p>默认实现 {@link DefaultBroker} 镜像当前 BacktestPortfolio 的 A 股规则：
 * 费用含佣金（有最低 5 元保底）、双向过户费（默认 0.001%）、卖出印花税与滑点；
 * 订单 {@code Enter.intendedCash} 为**含费预算**（投入 + 买入费用不得超过预算）。
 * 替换实现可注入自定义滑点模型、不同市场费率。
 */
public interface Broker {

    /**
     * 股票在快照日是否可以买入。
     * 默认规则：非停牌 + 非涨停。
     */
    boolean isBuyable(String code, MarketSnapshot snapshot);

    /**
     * 股票在快照日是否可以卖出。
     * 默认规则：非停牌 + 非跌停 + T+1 已过。
     */
    boolean isSellable(Position position, MarketSnapshot snapshot);

    /**
     * 按实际成交价判定是否可以买入（涨跌停基于成交价而非当日收盘价）。
     * 默认委托给 {@link #isBuyable}。
     *
     * @param fillPrice 实际执行价（次日开盘价），&le;0 表示无法成交
     */
    default boolean isBuyableAt(String code, double fillPrice, MarketSnapshot snapshot) {
        return isBuyable(code, snapshot);
    }

    /**
     * 按实际成交价判定是否可以卖出。
     * 默认委托给 {@link #isSellable}。
     *
     * @param fillPrice 实际执行价（次日开盘价），&le;0 表示无法成交
     */
    default boolean isSellableAt(Position position, double fillPrice, MarketSnapshot snapshot) {
        return isSellable(position, snapshot);
    }

    /** 单日最大成交量参与率（1.0=不限制）。 */
    default double maxParticipation() { return 1.0; }

    /** 按成交日的买入费用（默认委托固定费率 buyFee）。 */
    default double buyFee(double investment, java.time.LocalDate date) {
        return buyFee(investment);
    }

    /** 按成交日的卖出费用（默认委托固定费率 sellFee）。 */
    default double sellFee(double proceeds, java.time.LocalDate date) {
        return sellFee(proceeds);
    }

    /**
     * 估算买入订单的费用（佣金含最低保底 + 过户费 + 滑点，不含印花税）。
     * @param investment 投资金额
     * @return 预估费用
     */
    double buyFee(double investment);

    /**
     * 估算卖出订单的费用（印花税 + 佣金含最低保底 + 过户费 + 滑点）。
     * @param proceeds 卖出所得
     * @return 预估费用
     */
    double sellFee(double proceeds);
}
