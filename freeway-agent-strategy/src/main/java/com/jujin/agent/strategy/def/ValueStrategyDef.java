package com.jujin.agent.strategy.def;

import com.jujin.agent.strategy.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * 价值型策略定义 — 逆向+大市值+高股息+稳盈利。
 *
 * <p>选股画像: 百亿营收龙头,盈利稳定,分红可靠,估值便宜,不在风口。
 * 典型标的: 中国巨石(建材龙头,159亿营收,PE 18x)。
 *
 * <p>风险等级: 保守(低)。持仓周期: 6-12 个月。不止损,越跌越买。
 */
public final class ValueStrategyDef {

    private ValueStrategyDef() {}

    public static final String ID = "value";
    public static final String LABEL = "价值型";
    public static final String DESCRIPTION = "逆向+大市值+高股息:百亿龙头,等风来";
    public static final int SUGGESTED_DAYS = 120;
    public static final String BENCHMARK = "000905";

    /** 4 维旧路径权重 [tech, fund, sent, flow] */
    public static final double[] WEIGHTS_4D = {0.10, 0.60, 0.10, 0.20};

    /**
     * 因子权重 — 价值投资哲学:
     * <ul>
     *   <li>规模(25%): 百亿营收是底仓前提
     *   <li>分红+稳定(27%): 等得起的回报
     *   <li>质量(25%): 现金流扎实
     *   <li>估值(28%): 便宜才是硬道理
     *   <li>逆向(16%): 不追涨,捡冷门
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 估值: 越便宜越好 (28%)
        w.put(Factor.PE, -0.15);
        w.put(Factor.PB, -0.08);
        w.put(Factor.PS, -0.05);
        // 分红+稳定: 价值投资的核心回报 (30%)
        w.put(Factor.DIVIDEND, 0.15);
        w.put(Factor.STABILITY, 0.15);
        // 规模: 百亿营收才是价值底仓 (32%)
        w.put(Factor.REVENUE_SCALE, 0.20);
        w.put(Factor.ASSET_SCALE, 0.12);
        // 质量: 现金流扎实,不过度高杠杆 (25%)
        w.put(Factor.TRUE_PROFIT, 0.15);
        w.put(Factor.CASH_QUALITY, 0.10);
        w.put(Factor.EQUITY_MULTIPLIER, -0.10);
        // 逆向: 不追涨,但允许轻度上行 (16%)
        w.put(Factor.MOMENTUM, -0.06);
        w.put(Factor.PRICE52W, -0.04);
        w.put(Factor.SENTIMENT, -0.03);
        w.put(Factor.SECTOR_HEAT, -0.03);
        // 板块加速度: 冷转暖时进场 (10%)
        w.put(Factor.SECTOR_RS_ACCEL, 0.10);
        // 技术: 量价背离(吸筹)+庄影吸筹 (18%)
        w.put(Factor.VOL_PRICE_DIV, 0.05);
        w.put(Factor.ACCUMULATION, 0.08);
        w.put(Factor.REVERSAL, 0.05);
        // 辅助
        w.put(Factor.ROE, 0.03);
        w.put(Factor.CURRENT_RATIO, 0.03);
        w.put(Factor.DEBT, -0.03);
        w.put(Factor.SECTOR_EARNINGS, 0.03);
        w.put(Factor.ROADMAP, -0.05);
        // 不参与
        w.put(Factor.VOLUME, 0.0);
        w.put(Factor.EPS_GROWTH, 0.0);
        w.put(Factor.REV_GROWTH, 0.0);
        w.put(Factor.FLOW, 0.0);
        w.put(Factor.GROSS_MARGIN, 0.0);
        w.put(Factor.NET_MARGIN, 0.0);
        w.put(Factor.ROA, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);
        return w;
    }
}
