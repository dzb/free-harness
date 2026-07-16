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
     *   <li>成长(22%): EPS增速+营收增速,适度降权减少季报噪音
     *   <li>质量(25%): ROE+盈利稳定性,GARP要有质量底
     *   <li>估值(20%): 提权,PE/PB不贵才是"合理价格"
     *   <li>动量+行业(15%): 降低热度/情绪依赖
     * </ul>
     */
    public static Map<Factor, Double> factorWeights() {
        var w = new EnumMap<Factor, Double>(Factor.class);
        // 成长: 降权减少季报噪音 (30%→22%)
        w.put(Factor.EPS_GROWTH, 0.14);
        w.put(Factor.REV_GROWTH, 0.08);
        // 质量: 提STABILITY过滤盈利波动 (28%→25%)
        w.put(Factor.ROE, 0.14);
        w.put(Factor.TRUE_PROFIT, 0.07);
        w.put(Factor.GROSS_MARGIN, 0.04);
        w.put(Factor.NET_MARGIN, 0.04);
        w.put(Factor.STABILITY, 0.06);       // 3→6: 核心提升
        w.put(Factor.CURRENT_RATIO, 0.02);
        w.put(Factor.DEBT, -0.02);
        w.put(Factor.DIVIDEND, 0.05);         // 3→5
        // 估值: 提权 (15%→20%)
        w.put(Factor.PE, -0.14);              // -12→-14
        w.put(Factor.PB, -0.08);              // -6→-8
        w.put(Factor.PS, -0.04);              // -3→-4
        // 动量: 适度保留 (13%→10%)
        w.put(Factor.MOMENTUM, 0.06);
        w.put(Factor.PRICE52W, 0.04);
        w.put(Factor.VOLUME, 0.02);
        w.put(Factor.VOL_PRICE_DIV, 0.0);
        // 行业+情绪+资金: 降低热度 (13%→5%)
        w.put(Factor.SECTOR_EARNINGS, 0.06);
        w.put(Factor.SECTOR_HEAT, 0.0);       // 去热度(动量替代)
        w.put(Factor.SENTIMENT, 0.02);
        w.put(Factor.FLOW, 0.02);
        // 艾古理论
        w.put(Factor.REVERSAL, 0.0);
        w.put(Factor.ACCUMULATION, 0.06);
        w.put(Factor.ROADMAP, 0.10);
        // 规模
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
