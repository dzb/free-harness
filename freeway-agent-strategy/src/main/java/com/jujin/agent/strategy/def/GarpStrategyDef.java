package com.jujin.agent.strategy.def;

import com.jujin.agent.strategy.Factor;
import java.util.EnumMap;
import java.util.Map;

/**
 * GARP 策略定义 — 以合理价格买成长,增长与估值平衡。
 *
 * <p>选股画像: 高成长+中等估值+行业景气。盈利增速和营收增速是核心驱动力,
 * 同时要求估值不离谱。典型标的: 中际旭创(光模块龙头,利润+138%,PE合理),
 * 鹏辉能源(新能源,营收+49%,利润反转)。
 *
 * <p>风险等级: 平衡(中)。持仓周期: 2-4 个月。月度审视,止盈+30%。
 */
public final class GarpStrategyDef {

    private GarpStrategyDef() {}

    public static final String ID = "garp";
    public static final String LABEL = "GARP";
    public static final String DESCRIPTION = "以合理价格买成长:增长与估值平衡";
    public static final int SUGGESTED_DAYS = 80;
    public static final String BENCHMARK = "000906";

    public static final double[] WEIGHTS_4D = {0.30, 0.40, 0.15, 0.15};

    /**
     * 因子权重 — GARP 投资哲学:
     * <ul>
     *   <li>成长(30%): EPS增速+营收增速,核心驱动力
     *   <li>质量(28%): ROE+盈利能力,成长必须建立在质量上
     *   <li>估值(15%): PE/PB不能太贵
     *   <li>动量+行业(26%): 顺势而为,站在风口
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 成长: 核心驱动力 (30%)
        w.put(Factor.EPS_GROWTH, 0.20);
        w.put(Factor.REV_GROWTH, 0.10);
        // 质量: 成长必须建立在质量上 (28%)
        w.put(Factor.ROE, 0.15);
        w.put(Factor.TRUE_PROFIT, 0.08);
        w.put(Factor.GROSS_MARGIN, 0.05);
        w.put(Factor.NET_MARGIN, 0.05);
        w.put(Factor.STABILITY, 0.03);
        w.put(Factor.CURRENT_RATIO, 0.02);
        w.put(Factor.DEBT, -0.02);
        w.put(Factor.DIVIDEND, 0.03);
        // 估值: "合理价格"是GARP核心 — 不能为成长付太高溢价
        w.put(Factor.PE, -0.12);
        w.put(Factor.PB, -0.06);
        w.put(Factor.PS, -0.03);
        // 动量: 顺势 (13%)
        w.put(Factor.MOMENTUM, 0.08);
        w.put(Factor.PRICE52W, 0.05);
        w.put(Factor.VOLUME, 0.03);
        w.put(Factor.VOL_PRICE_DIV, 0.0);
        // 行业+情绪+资金 (13%)
        w.put(Factor.SECTOR_EARNINGS, 0.08);
        w.put(Factor.SECTOR_HEAT, 0.03);
        w.put(Factor.SENTIMENT, 0.03);
        w.put(Factor.FLOW, 0.03);
        // 艾古理论
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.08);
        w.put(Factor.ROADMAP, 0.10);
        // 规模: 偏好有一定体量的成长股(过滤纯概念小微盘)
        w.put(Factor.REVENUE_SCALE, 0.05);
        w.put(Factor.ASSET_SCALE, 0.03);
        // 其他质量
        w.put(Factor.EQUITY_MULTIPLIER, -0.05);
        w.put(Factor.CASH_QUALITY, 0.03);
        w.put(Factor.ROA, 0.0);
        w.put(Factor.ASSET_TURNOVER, 0.0);
        w.put(Factor.SECTOR_RS_ACCEL, 0.0);
        return w;
    }
}
