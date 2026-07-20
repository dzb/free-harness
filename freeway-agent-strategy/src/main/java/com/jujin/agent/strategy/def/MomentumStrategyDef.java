package com.jujin.agent.strategy.def;

import com.jujin.agent.strategy.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * 动量策略定义 — 趋势跟随+热点追逐+去弱留强。
 *
 * <p>选股画像: 强势趋势,热门板块,放量突破。偏小市值(弹性大),
 * 不关心估值和基本面,纯价格行为+情绪+资金驱动。
 *
 * <p>风险等级: 激进(高)。持仓周期: 天到周。严格止损,快速轮换。
 */
public final class MomentumStrategyDef {

    private MomentumStrategyDef() {}

    public static final String ID = "momentum";
    public static final String LABEL = "动量型";
    public static final String DESCRIPTION = "趋势跟随+热点追逐+去弱留强:偏小市值弹性";
    public static final int SUGGESTED_DAYS = 40;
    public static final String BENCHMARK = "000905";

    public static final double[] WEIGHTS_4D = {0.28, 0.20, 0.32, 0.20};

    /**
     * 因子权重 — 趋势跟随哲学:
     * <ul>
     *   <li>板块风口(35%): 站在光里 — 热板块+领涨股=动量核心
     *   <li>趋势强度(44%): 价格趋势确认 — 方向对+量确认
     *   <li>情绪+资金(15%): 众人拾柴 — 低权重辅助验证
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 板块风口: 站在光里 (35%) — 动量最不该错过的alpha来源
        w.put(Factor.SECTOR_HEAT, 0.15);
        w.put(Factor.MOMENTUM_LEADERSHIP, 0.12);
        w.put(Factor.SECTOR_EARNINGS, 0.08);
        // 核心: 趋势强度 (44%)
        w.put(Factor.MOMENTUM, 0.20);
        w.put(Factor.PRICE52W, 0.12);
        w.put(Factor.MOMENTUM_CONFIRMED, 0.12);
        w.put(Factor.MOMENTUM_ACCEL, 0.0);       // 加速度=导数,放大噪音,弃用
        // 情绪+资金: 辅助验证 (15%)
        w.put(Factor.SENTIMENT, 0.06);
        w.put(Factor.FLOW, 0.05);
        w.put(Factor.VOLUME, 0.04);
        // 量价背离(负相关:背离=风险) (5%)
        w.put(Factor.VOL_PRICE_DIV, -0.05);
        // 不参与 — 去掉小市值偏好,让趋势本身说话
        w.put(Factor.REVENUE_SCALE, 0.0);
        w.put(Factor.ASSET_SCALE, 0.0);
        // 不参与
        w.put(Factor.PE, 0.0);
        w.put(Factor.PB, 0.0);
        w.put(Factor.PS, 0.0);
        w.put(Factor.DIVIDEND, 0.0);
        w.put(Factor.ROE, 0.0);
        w.put(Factor.GROSS_MARGIN, 0.0);
        w.put(Factor.NET_MARGIN, 0.0);
        w.put(Factor.STABILITY, 0.0);
        w.put(Factor.CURRENT_RATIO, 0.0);
        w.put(Factor.DEBT, 0.0);
        w.put(Factor.EPS_GROWTH, 0.0);
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.SECTOR_RS_ACCEL, 0.0);
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.0);
        w.put(Factor.ROADMAP, 0.0);
        return w;
    }
}
