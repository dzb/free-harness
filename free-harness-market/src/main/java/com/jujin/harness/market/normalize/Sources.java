package com.jujin.harness.market.normalize;

import com.jujin.harness.market.normalize.SourceSpec.Adjust;
import com.jujin.harness.market.normalize.SourceSpec.AmountUnit;
import com.jujin.harness.market.normalize.SourceSpec.Depth;
import com.jujin.harness.market.normalize.SourceSpec.VolumeUnit;

/** 各数据源的口径声明（client 的 {@code spec()} 直接返回这里的常量）。 */
public final class Sources {

    private Sources() {}

    /** 腾讯：raw；板块量纲已在源侧区分（非 688 手 / 688 股）→ 出口即 canonical。 */
    public static final SourceSpec TENCENT = new SourceSpec("tencent", Adjust.NONE,
        VolumeUnit.CANONICAL, AmountUnit.NONE, 2, true, Depth.FULL);

    /** 新浪：raw；client 出口已做 股→手（688 不换算）→ 出口即 canonical。 */
    public static final SourceSpec SINA = new SourceSpec("sina", Adjust.NONE,
        VolumeUnit.CANONICAL, AmountUnit.NONE, 2, true, Depth.LIMITED_500);

    /**
     * 东财：raw；成交量<b>所有板块都是手</b>（688 实测 828,974 手 ≈ amount/close/100）
     * → 688 需 ×100 换成股。成交额=元。
     */
    public static final SourceSpec EASTMONEY = new SourceSpec("eastmoney", Adjust.NONE,
        VolumeUnit.LOTS, AmountUnit.YUAN, 2, true, Depth.FULL);

    /**
     * TickFlow：raw；成交量**全板块都是手**（688981 实测 718,480 手、amount≈vol×100×close）、
     * 成交额=元（响应自带 amount 数组）；单次最多 2000 根 → 深度 FULL 但按 2000 根声明。
     */
    public static final SourceSpec TICKFLOW = new SourceSpec("tickflow", Adjust.NONE,
        VolumeUnit.LOTS, AmountUnit.YUAN, 2, true, Depth.LIMITED_TICKFLOW_2000);

    /** 百度：字段含义未核实（volume/amount 列序有历史混淆）→ 拒绝入市。 */
    public static final SourceSpec BAIDU = new SourceSpec("baidu", Adjust.UNKNOWN,
        VolumeUnit.UNKNOWN, AmountUnit.UNKNOWN, 2, true, Depth.UNKNOWN);

    /** 同花顺：官方 historical 的 volume/turnover 单位未核实 → 拒绝入市（宁缺勿错）。 */
    public static final SourceSpec HITHINK = new SourceSpec("hithink", Adjust.UNKNOWN,
        VolumeUnit.UNKNOWN, AmountUnit.UNKNOWN, 2, true, Depth.LIMITED_420);
}
