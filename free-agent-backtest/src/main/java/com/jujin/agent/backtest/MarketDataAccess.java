package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;

import java.time.LocalDate;
import java.util.OptionalDouble;

/**
 * 市场数据获取接口 — 回测引擎通过此接口获取任意历史日期的数据。
 * <p>默认实现 KlineMarketDataAccess 基于 KlineStore + SectorHeatService。
 * 测试时可注入内存实现。
 */
public interface MarketDataAccess {

    /** 获取指定日期的完整市场快照 */
    MarketSnapshot snapshot(LocalDate date, Market market);

    /** 获取单只股票在指定日期的收盘价 */
    OptionalDouble closingPrice(String code, Market market, LocalDate date);

    /** 获取单只股票在指定日期的开盘价（用于 NextOpenFill）。 */
    OptionalDouble openPrice(String code, Market market, LocalDate date);

    /** 向前回溯最近的有效价格（停牌时用） */
    OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback);

    /**
     * 基准指数收盘价（独立指数命名空间）— 指数不随个股 K 线存储。
     * @param prefixedCode 带前缀的指数代码（如 "SH000905"）
     */
    default OptionalDouble benchmarkClose(String prefixedCode, LocalDate date) {
        return OptionalDouble.empty();
    }

}
