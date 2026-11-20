package com.jujin.harness.market.normalize;

import com.jujin.harness.market.normalize.SourceSpec.Adjust;
import com.jujin.harness.market.normalize.SourceSpec.AmountUnit;
import com.jujin.harness.market.normalize.SourceSpec.VolumeUnit;

/**
 * 库内唯一口径（canonical）——**以现有库实测为准，不改变历史语义**。
 *
 * <p>实测（2026-11-20，真库 market.db，只读）：
 * <ul>
 *   <li>复权：{@code adjust=NONE}（raw）</li>
 *   <li>成交额：<b>元</b>——600519 2024-11-18 {@code amount/(volume×100×close)=0.9997}；
 *       688981 同日 {@code amount/(volume×close)=1.0000}</li>
 *   <li>成交量：<b>非 688 = 手；688 = 股</b>（历史既定语义）——
 *       600519 2024-11-18 volume=27092、amount≈27092×100×1559；
 *       688981 2024-11-18 volume=82,897,403、amount≈82,897,403×92.30。
 *       <b>已知欠账</b>：688 与其余板块量纲不一致；统一需一次性迁移并重建因子，另行评估。
 *       判定单点：{@link #volumeUnitFor(String)}。</li>
 *   <li>价格：2 位小数</li>
 * </ul>
 */
public final class Canonical {

    public static final Adjust ADJUST = Adjust.NONE;
    public static final AmountUnit AMOUNT_UNIT = AmountUnit.YUAN;
    public static final int PRICE_SCALE = 2;

    /** 每手股数（非 688）。 */
    public static final long SHARES_PER_LOT = 100L;

    private Canonical() {}

    /**
     * 该代码的 canonical 成交量单位——**全仓唯一判定点**（不要在别处重复 if）。
     * 688 = 股（历史既定，见类注释的已知欠账）；其余 = 手。
     */
    public static VolumeUnit volumeUnitFor(String code) {
        return code != null && code.startsWith("688") ? VolumeUnit.SHARES : VolumeUnit.LOTS;
    }

    /** canonical 成交量换算成"股"（amount/(股×价) 校验用）。 */
    public static long toShares(String code, long canonicalVolume) {
        return volumeUnitFor(code) == VolumeUnit.SHARES
            ? canonicalVolume : canonicalVolume * SHARES_PER_LOT;
    }
}
