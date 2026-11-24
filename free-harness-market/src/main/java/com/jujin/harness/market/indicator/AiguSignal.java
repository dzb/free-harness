package com.jujin.harness.market.indicator;

/**
 * 艾古框架的信号对象 — 一条规则在某一根K线上的判定结果。
 *
 * <p>规则编号沿用原文：R1 震荡放量盘整 … R8 缩量下跌；
 * 空头侧规则为做多规则的镜像（A股个股不能做空，只用于否决/离场）。
 */
public record AiguSignal(
    AiguRule rule,
    AiguSide side,
    double confidence,   // 0-100
    int barIndex,        // 信号发生的K线索引
    String detail        // 中文证据（复盘/日志用）
) {
    public boolean bull() { return side == AiguSide.BULL; }
    public boolean bear() { return side == AiguSide.BEAR; }

    /** 规则目录（原文 R1-R8 + 逆击/否决/镜像）。 */
    public enum AiguRule {
        // ── 买入规则 ──
        R1_BEARISH_CONGESTION("R1 震荡放量盘整（突破即末路）"),
        R2_BULL_REVERSAL("R2 有效逆击（放量长阳反包）"),
        R3_SHAKEOUT_DONE("R3 超买区空头回吐完成"),
        R4_DOUBLE_BOTTOM("R4 双底突破"),
        R4_HEAD_SHOULDERS("R4 头肩底突破（双底家族）"),
        R5_THREE_WAVE_DOWN("R5 空头三浪跌末端"),
        R6_IPO_PATTERN("R6 次新股牛股形态"),
        R7_STRONG_BULL("R7 超买区再放量歼空"),
        R8_HEALTHY_EXHAUST("R8 缩量下跌健康释放"),

        // ── 否决/离场 ──
        BEARISH_STRIKE("空头逆击（走势极好+放量不涨）"),
        DISTRIBUTION_DAY("出货日（分时否决的日线代理）"),
        ACCEL_TOP("加速赶顶（高位加速+放量）"),
        OVERHEAD_PRESSURE("上方抛压地图否决"),

        // ── 空头镜像（A股个股不可做空，仅否决/离场）──
        SHORT_REVERSAL("空头有效逆击（放量长阴反包）"),
        SHORT_DOUBLE_TOP("空头双顶破位"),
        SHORT_EXHAUSTION("多头耗尽（价量双高潮）");

        private final String label;

        AiguRule(String label) { this.label = label; }

        public String label() { return label; }
    }

    public enum AiguSide { BULL, BEAR }
}
