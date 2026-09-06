package com.jujin.harness.backtest;

import com.jujin.harness.data.Market;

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

    /**
     * 飞刀判定(艾古量价) — 价跌量增 = 下跌中继(拦), 价跌量缩 = 抛压枯竭吸筹区(放行):
     * 收盘价低于 10 个交易日前 且 近5日均量 > 60日均量 → 仍在放量下跌, 不接。
     * 数据不足或实现方不支持时默认 false(不拦截)。
     */
    default boolean isKnifeFalling(String code, Market market, LocalDate date) {
        return false;
    }

    /**
     * 出货日判定 — 艾古"分时一票否决"的日线代理:
     * 放量 + (长上影∧收盘低位 ‖ 假突破) 的当日不建仓。
     * 数据不足或实现方不支持时默认 false(不拦截)。
     */
    default boolean isTrapDay(String code, Market market, LocalDate date) {
        return false;
    }

}
