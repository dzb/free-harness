package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;

import java.time.LocalDate;

/**
 * 成交模型 — 决定以什么价格执行订单。
 *
 * <p>回测与 paper 实盘共用同一 FillModel, 从根上对齐成交逻辑。
 */
@FunctionalInterface
public interface FillModel {

    /**
     * 返回执行价格。
     *
     * @param code      股票代码
     * @param fillDate  执行日
     * @param mkt       市场(CN/US/HK)
     * @param market    市场数据访问(用于获取开盘价/上一日收盘价等)
     * @return 执行价格, &le;0 表示无法成交
     */
    double fillPrice(String code, LocalDate fillDate, Market mkt, MarketDataAccess market);

    /** 次日开盘成交(默认, 消除前视偏差)。无价格返回-1(不可成交)。 */
    static FillModel nextOpen() {
        return (code, date, mkt, m) -> m.openPrice(code, mkt, date).orElse(-1);
    }

    /** 当日收盘成交(有前视偏差, 仅用于改动前后对比)。无价格返回-1(不可成交)。 */
    static FillModel sameDayClose() {
        return (code, date, mkt, m) -> m.closingPrice(code, mkt, date).orElse(-1);
    }
}
