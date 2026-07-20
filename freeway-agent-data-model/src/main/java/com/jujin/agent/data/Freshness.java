package com.jujin.agent.data;

/**
 * 数据新鲜度要求 — 消费端声明可接受的数据过期程度。
 *
 * <p>每个值对应一个容忍天数上限，数据层据此决定是否需要触发采集。
 *
 * <pre>
 *   REALTIME        → 必须实时（行情报价）
 *   TODAY           → 当天数据即可
 *   LAST_TRADING_DAY → 最近交易日即可（容忍 1 天）
 *   RECENT          → 近几天内可接受（容忍 3 天）
 *   WEEK            → 一周内可接受（容忍 7 天）
 *   ANY             → 有就行，不检查新鲜度
 * </pre>
 */
public enum Freshness {

    REALTIME(0),
    TODAY(0),
    LAST_TRADING_DAY(1),
    RECENT(3),
    WEEK(7),
    ANY(Integer.MAX_VALUE);

    private final int maxDays;

    Freshness(int maxDays) {
        this.maxDays = maxDays;
    }

    /** 容忍的最大日历天数（0 = 必须当天/实时，Integer.MAX_VALUE = 不限） */
    public int maxDays() { return maxDays; }
}
