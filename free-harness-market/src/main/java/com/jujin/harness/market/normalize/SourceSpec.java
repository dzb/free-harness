package com.jujin.harness.market.normalize;

/**
 * 数据源口径契约（源侧声明，adapter 出口负责转成 canonical）。
 *
 * <p>每接一个源都要重新踩单位坑（688 股/手特例就是活证据）——把"源是什么口径"
 * 收成一份声明，转换与校验交给 {@link BarNormalizer}，不再散落在各 client 的 /100。
 */
public record SourceSpec(
    String name,
    Adjust adjust,
    VolumeUnit volumeUnit,
    AmountUnit amountUnit,
    int priceScale,
    boolean supportsZeroVolume,
    Depth depth) {

    /** 复权口径。 */
    public enum Adjust { NONE, QFQ, UNKNOWN }

    /**
     * 源输出的成交量单位。
     *
     * <p>{@link #CANONICAL} = 该 client 出口已按库内口径规范化（如腾讯/新浪各自处理过板块差异）；
     * {@link #LOTS} = 所有板块都是手（东财）；{@link #SHARES} = 所有板块都是股；
     * {@link #UNKNOWN} = 口径未确定 → 拒绝入市（宁缺勿错）。
     */
    public enum VolumeUnit { CANONICAL, LOTS, SHARES, UNKNOWN }

    /** 成交额单位。{@link #NONE} = 源不提供。 */
    public enum AmountUnit { YUAN, WAN_YUAN, NONE, UNKNOWN }

    /** 深度能力声明。 */
    public enum Depth { FULL, LIMITED_TICKFLOW_2000, LIMITED_500, LIMITED_420, UNKNOWN }
}
