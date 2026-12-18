package com.jujin.harness.backtest.execution;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.CorporateEventStore;

import java.time.LocalDate;
import java.util.List;
import java.util.OptionalDouble;

/**
 * 市场数据获取接口 — 回测引擎通过此接口获取任意历史日期的数据。
 * <p>默认实现 KLineMarketDataAccess 基于 KLineStore + SectorHeatService。
 * 测试时可注入内存实现。
 */
public interface MarketDataAccess {

    /** 获取指定日期的完整市场快照 */
    MarketSnapshot snapshot(LocalDate date, Market market);

    /**
     * 新一轮回测开始前清空实现侧的运行缓存（snapshot 缓存/共享 K 线窗口）。
     *
     * <p>审计 F-5：{@code KLineMarketDataAccess} 是 IoC 单例，其 snapshotCache
     * 跨多次回测单调增长（一次多年区间即可累积数百 MB）且会把上一轮的价格窗口
     * 喂给下一轮。引擎在每次 run 开始调用本方法，实现方应重置全部派生缓存。
     * 默认 no-op（无缓存实现不受影响）。
     */
    default void resetRunCaches() { }

    /** 获取单只股票在指定日期的收盘价 */
    OptionalDouble closingPrice(String code, Market market, LocalDate date);

    /** 当日是否 exact-day 有 bar（停牌判定用；默认按 closingPrice 是否有值）。 */
    default boolean hasBarOn(String code, Market market, LocalDate date) {
        return closingPrice(code, market, date).isPresent();
    }

    /** 获取单只股票在指定日期的开盘价（用于 NextOpenFill）。 */
    OptionalDouble openPrice(String code, Market market, LocalDate date);

    /** 指定日期 exact-day 成交量（合约单位=股，非手；实现须做 canonical→股换算）；未知返回 -1，无 bar 返回 0。 */
    default double volume(String code, Market market, LocalDate date) {
        return -1;
    }

    /** 指定日期股票名称（ST 判定用）；未知返回 null。 */
    default String stockName(String code, Market market, LocalDate date) {
        return null;
    }

    /** 是否新股上市前 5 个交易日内（含首日，无涨跌幅限制）。 */
    default boolean isNewListing(String code, Market market, LocalDate date) {
        return false;
    }

    /** 当日除权除息事件；默认无事件（测试/轻量实现无需感知公司行动）。 */
    default List<CorporateEventStore.CorporateEvent> corporateEvents(
            String code, Market market, LocalDate date) {
        return List.of();
    }

    /** 公司行动事件源是否可用；回测结果用它区分“无事件”和“没有事件数据”。 */
    default boolean corporateEventSourceAvailable() {
        return true;
    }

    /** 成交时间及来源；MINUTE_* 表示取到了分钟线，MODEL_OPEN 为日线模型回退。 */
    record FillTime(java.time.LocalDateTime at, String source) {}

    default FillTime fillTime(String code, LocalDate date) {
        return new FillTime(date.atTime(9, 30), "MODEL_OPEN");
    }

    /** 单股事件同步覆盖状态（COVERED/EMPTY/ERROR/UNKNOWN）。 */
    default CorporateEventStore.Coverage corporateEventCoverage(String code, Market market) {
        return CorporateEventStore.Coverage.UNKNOWN;
    }

    /** 快照/择时使用的指数代码；绩效基准由 BacktestConfig 单独给出。 */
    default String snapshotBenchmarkCode() {
        return null;
    }

    /** 数据访问侧的可观测计数（SQL 次数、返回行数、缓存规模等）。 */
    default java.util.Map<String, Object> metrics() {
        return java.util.Map.of();
    }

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

    /**
     * 基准指数 200 日均线是否处于上升趋势 — 艾古"真牛"门禁。
     * <p>价格>200MA 但 200MA 本身仍下行 = 熊市反弹(假牛), 不接;
     * 仅当 200MA 拐头向上才视为确认的多头趋势(艾古"大周期方向")。
     * 数据不足或实现方不支持时默认 true(不拦截)。
     */
    default boolean benchmarkMa200Rising(LocalDate date) {
        return true;
    }

}
