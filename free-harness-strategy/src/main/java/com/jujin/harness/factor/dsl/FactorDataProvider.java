package com.jujin.harness.factor.dsl;

import java.util.List;

/** 因子求值数据视图（宿主白名单字段；缺失返回 null，不伪造）。 */
public interface FactorDataProvider {

    default void beginRange(String start, String end) { }

    /** 宿主按 DSL 最大窗口设置回看天数（默认 500）；provider 可据此裁剪缓存。 */
    default void setLookbackDays(int days) { }

    /**
     * 按当前 beginRange/lookbackDays 声明的范围批量预取候选代码数据（K 线/因子/基本面），
     * 避免求值时逐码查询；默认 no-op，合成/测试 provider 可不实现。
     */
    default void prefetch(List<String> codes) { }

    List<String> tradingDates(String start, String end);

    /** 截面候选代码（默认按流动性抽样，上限由调用方约束）。 */
    List<String> universeCodes(int limit);

    /** asOf 当日可见的数值字段；缺失 null。 */
    Double value(String code, String date, String field);

    /** asOf 当日可见的分组字段；缺失 null。 */
    String category(String code, String date, String field);

    /** 截至 date（含）最近 n 个交易日的字段序列（旧→新）；不足/含缺失由求值器处理。 */
    List<Double> series(String code, String date, String field, int n);

    /** 代码在区间内是否有数据（未知代码 warning 用）；默认 true 便于合成 provider。 */
    default boolean hasData(String code, String start, String end) { return true; }
}
