package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import java.util.List;

/**
 * 艾古规则检测器 — R1-R8 + 高频形态 可量化买/卖规则的布尔信号+置信度聚合(原文第三/五/六章)。
 *
 * <p><b>买入触发</b>(任一):
 * <ul>
 *   <li>R2 有效逆击 — 一票通过: 放量长阳反包前阴, 实体占比&gt;0.6, 量比&gt;1.5,
 *       收盘收复前阴开盘价</li>
 *   <li>R3 超买区空头回吐完成 — 已停用(实测胜率25%)</li>
 *   <li>R4 双底突破 — 两低点相近且处低位, 放量站上颈线</li>
 *   <li>R8 缩量见底 — 价创新低量接近新低(≤1.2×), 次日收阳确认。
 *       注: 曾按 R4 recipe 重写(结构+点火)实测唯一触发(2025-05-09 中广天择)
 *       恰好挤掉同日两个 R4 大赢家(恒而达/爱朋医疗)后 7 天失败, 级联 -9pt, 已回滚。
 *       结论: R8 不要碰触发链</li>
 *   <li>头肩底 — 头低于双肩、双肩对称、颈线近水平, 放量(≥1.8x)过颈线(≥2%)</li>
 *   <li>黄金坑 — 恐慌挖坑(≥10%/15日内/坑底放量)后收复坑深50%</li>
 *   <li>多头突出部 — 窄箱(4-12%)缩量僵局被放量打破(区别于R1宽箱)</li>
 *   <li>加速赶底反弹 — 低位加速跌(空头最后一击)后首次止跌收阳</li>
 * </ul>
 *
 * <p><b>否决/离场</b>(一票反对, 优先级高于触发):
 * <ul>
 *   <li>R1 震荡放量盘整 = 多头不利("突破即末路")</li>
 *   <li>空头逆击(走势极好+放量不涨)</li>
 *   <li>分时否决日线代理(出货日: 放量+长上影收低/假突破)</li>
 *   <li>加速赶顶(高位加速+放量=多头耗尽) — 否决入场并清仓离场</li>
 * </ul>
 *
 * <p><b>置信度</b>: 每个R规则输出 0-100 置信度, 用于入场时机评分(非二元触发)。
 */
public final class AiguSignalDetector {

    private AiguSignalDetector() {}

    /** 聚合信号 — 含布尔触发和 0-100 置信度。 */
    public record Signals(
        boolean bullReversal,       // R2 有效逆击
        boolean shakeoutDone,       // R3 空头回吐完成(已停用)
        boolean doubleBottom,       // R4 双底突破
        boolean healthyExhaust,     // R8 缩量新低+止跌
        boolean headShoulders,      // 头肩底颈线突破
        boolean goldenPit,          // 黄金坑收复
        boolean bullProtrusion,     // 多头突出部(窄箱放量突出)
        boolean accelBottomBounce,  // 加速赶底后首稳
        boolean bearishCongestion,  // R1 震荡放量盘整(否决)
        boolean bearishStrike,      // 空头逆击(否决)
        boolean trapDay,            // 出货日(否决)
        boolean exhaustionTop,      // 加速赶顶(否决+离场)
        double r2Confidence,        // R2 置信度 0-100
        double r4Confidence,        // R4 置信度 0-100
        double r8Confidence,        // R8 置信度 0-100
        double vetoPenalty          // 否决惩罚 0-100
    ) {
        /**
         * 触发链 = 实测有效的三规则(R2逆击/R4双底/R8缩量见底)。
         * 头肩底/黄金坑/突出部/加速赶底首稳 已实现但【未接入触发】—
         * 实测(2025-01→2026-08)触发密度过高(头肩底64次/黄金坑57次)挤占优质信号槽位,
         * 净收益 +73% → -21%; 待引入更强的上下文过滤(趋势位置/筹码配合)后再评估启用。
         */
        public boolean entryTriggered() {
            return bullReversal || doubleBottom || healthyExhaust;
        }
        public boolean vetoed() {
            return bearishCongestion || bearishStrike || trapDay;
        }
        /**
         * 入场时机评分 0-100:
         * - 无触发信号: 返回 0
         * - 有触发但被否决: 返回 0
         * - 有触发且未否决: 返回触发规则的置信度
         */
        public double entryTimingScore() {
            if (!entryTriggered() || vetoed()) return 0;
            if (bullReversal) return r2Confidence;
            if (doubleBottom) return r4Confidence;
            if (healthyExhaust) return r8Confidence;
            return 0;
        }
        public String describe() {
            if (vetoed()) {
                if (bearishCongestion) return "R1震荡放量盘整";
                if (bearishStrike) return "空头逆击";
                return "出货日否决";
            }
            // 真实触发优先 + 伴随形态后缀 — 旧版头肩底排在 R4/R8 前面显示,
            // 导致复盘把 R4/R8 触发的单子全记到头肩底名下, 归因失真
            if (bullReversal) return "R2有效逆击" + companions();
            if (doubleBottom) return "R4双底突破" + companions();
            if (healthyExhaust) return "R8缩量见底" + companions();
            if (headShoulders) return "头肩底突破(仅伴随)";
            if (goldenPit) return "黄金坑收复(仅伴随)";
            if (bullProtrusion) return "多头突出部";
            if (accelBottomBounce) return "加速赶底首稳";
            return "无信号";
        }

        /** 伴随形态后缀 — 与真实触发并存的观测形态, 供复盘区分信号纯度。 */
        private String companions() {
            var c = new StringBuilder();
            if (headShoulders) c.append("+头肩底伴随");
            if (goldenPit) c.append("+黄金坑伴随");
            if (bullProtrusion) c.append("+突出部伴随");
            if (accelBottomBounce) c.append("+赶底首稳伴随");
            return c.toString();
        }
    }

    /**
     * 扫描截至最后一根K线的全部规则, 返回布尔信号+置信度。
     * 注: R3(超买区回吐完成)实测 n=51 胜率25% 均值-0.9%, 已从触发链停用 —
     * 低开高走在A股小票上高频出现, 形态语义被稀释; 待引入分时确认后重启。
     * @param bars 日K线(至少80根, 复权口径一致)
     */
    public static Signals detect(List<? extends KLineBar> bars) {
        int n = bars.size();
        boolean r2 = bullReversal(bars, n - 1);
        double r2Conf = r2 ? bullReversalConfidence(bars, n - 1) : 0;
        boolean r4 = !r2 && doubleBottom(bars);
        double r4Conf = r4 ? doubleBottomConfidence(bars) : 0;
        boolean r8 = !r2 && !r4 && healthyExhaust(bars);
        double r8Conf = r8 ? healthyExhaustConfidence(bars) : 0;
        boolean r1 = bearishCongestion(bars);
        boolean strike = bearishStrike(bars);
        boolean trap = DistributionDayDetector.isDistributionDay(bars);
        // 否决惩罚: 有否决信号时返回 100(完全否决), 否则 0
        double vetoPenalty = (r1 || strike || trap) ? 100 : 0;
        // 高频形态仅计算供观测, 不参与触发(entryTriggered 控制开关)
        boolean hs  = headShouldersBottom(bars);
        boolean gp  = goldenPit(bars);
        boolean bp  = bullProtrusion(bars);
        boolean ab  = accelBottomBounce(bars);
        boolean top = acceleration(bars) == Exhaustion.TOP;
        return new Signals(r2, false, r4, r8, hs, gp, bp, ab, r1, strike, trap, top,
            r2Conf, r4Conf, r8Conf, vetoPenalty);
    }

    // ═══════════════════════════════════════════════════
    // R2 有效逆击 — 一票通过
    // ═══════════════════════════════════════════════════

    /**
     * 下跌趋势中放量长阳反包前阴:
     * close&gt;open, 实体/range&gt;0.6, 量比&gt;1.5, 收盘 ≥ 前阴开盘价, 前日为阴线。
     */
    static boolean bullReversal(List<? extends KLineBar> bars, int i) {
        if (i < 21) return false;
        KLineBar b = bars.get(i), prev = bars.get(i - 1);
        boolean prevBear = prev.close().compareTo(prev.open()) < 0;
        if (!prevBear) return false;
        double body = b.close().doubleValue() - b.open().doubleValue();
        double range = b.high().doubleValue() - b.low().doubleValue();
        if (range <= 0 || body <= 0 || body / range <= 0.6) return false;
        if (AiguPrimitives.volRatio(bars, i, 20) < 1.5) return false;
        // 下跌趋势前提: 10日前价位高于现价
        if (bars.get(i - 10).close().doubleValue() <= b.close().doubleValue()) return false;
        return b.close().doubleValue() >= prev.open().doubleValue();
    }

    /**
     * R2 有效逆击置信度 0-100:
     * - 量比贡献: (volRatio - 1.5) * 20, 上限 40
     * - 实体占比贡献: (bodyRatio - 0.6) * 100, 上限 30
     * - 反包程度贡献: (close - prevOpen) / prevOpen * 100, 上限 30
     */
    static double bullReversalConfidence(List<? extends KLineBar> bars, int i) {
        KLineBar b = bars.get(i), prev = bars.get(i - 1);
        double volRatio = AiguPrimitives.volRatio(bars, i, 20);
        double body = b.close().doubleValue() - b.open().doubleValue();
        double range = b.high().doubleValue() - b.low().doubleValue();
        double bodyRatio = range > 0 ? body / range : 0;
        double prevOpen = prev.open().doubleValue();
        double engulfPct = prevOpen > 0 ? (b.close().doubleValue() - prevOpen) / prevOpen : 0;

        double conf = 0;
        conf += Math.min(40, (volRatio - 1.5) * 20);       // 量比贡献
        conf += Math.min(30, (bodyRatio - 0.6) * 100);     // 实体占比贡献
        conf += Math.min(30, engulfPct * 100);              // 反包程度贡献
        return Math.max(0, Math.min(100, conf));
    }

    // ═══════════════════════════════════════════════════
    // R3 超买区空头回吐完成
    // ═══════════════════════════════════════════════════

    /**
     * 近10日内: 先有超买(RSI>65)伴随缩量横盘, 再出现单日大幅低开高走收复(空头被迫回吐)。
     * 超买前提 = 已确立上升趋势(收盘 > MA60) — 弱势股的低开高走是反弹而非回吐。
     */
    static boolean shakeoutDone(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (AiguPrimitives.bias(bars, n - 1, 60) <= 0) return false; // 上升趋势前提
        for (int j = Math.max(n - 3, 15); j < n; j++) {
            KLineBar d = bars.get(j), prev = bars.get(j - 1);
            // 大幅低开(≥2%) 且 收高(收盘≥昨收)
            boolean gapDown = d.open().doubleValue() <= prev.close().doubleValue() * 0.98;
            boolean recovered = d.close().compareTo(prev.close()) >= 0;
            if (!gapDown || !recovered) continue;
            double volJ = AiguPrimitives.volRatio(bars, j, 20);
            if (volJ < 1.2) continue;
            // 前5日曾处超买区且量能递减(横盘消化)
            double maxRsi = 0;
            for (int k = j - 6; k < j - 1; k++) {
                maxRsi = Math.max(maxRsi, AiguPrimitives.rsi(bars, k, 14));
            }
            if (maxRsi > 65) return true;
        }
        return false;
    }

    // ═══════════════════════════════════════════════════
    // R4 双底突破
    // ═══════════════════════════════════════════════════

    /**
     * 近60日内两个低点相差<3%, 间隔10-35根; 双底须处近120日区间下沿40%内
     * (低位双底才有意义); 当日放量(量比>1.8)以≥1%幅度首次站上颈线。
     * 注: 曾收紧至 2% 实测把 4 个大赢家(锴威特/东岳硅材等强动量突破)全挡掉,
     * 剩下全是输家 — 突破幅度不预测成功, 回退 1%, 靠置信度分级+仓位区分。
     */
    static boolean doubleBottom(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 122) return false;
        int last = n - 1;
        if (AiguPrimitives.volRatio(bars, last, 20) < 1.8) return false;
        double rLo = Double.MAX_VALUE, rHi = 0;
        for (int k = Math.max(0, last - 119); k <= last; k++) {
            rLo = Math.min(rLo, bars.get(k).low().doubleValue());
            rHi = Math.max(rHi, bars.get(k).high().doubleValue());
        }
        double band = rHi - rLo;
        if (band <= 0) return false;
        double close = bars.get(last).close().doubleValue();
        for (int i2 = last - 4; i2 >= Math.max(last - 40, 12); i2--) {
            for (int i1 = i2 - 10; i1 >= Math.max(last - 60, 2); i1--) {
                double l1 = bars.get(i1).low().doubleValue();
                double l2 = bars.get(i2).low().doubleValue();
                if (Math.abs(l1 - l2) / Math.min(l1, l2) > 0.03) continue;
                // 低位双底: 底部须在区间下沿40%内
                if ((Math.min(l1, l2) - rLo) / band > 0.40) continue;
                double neck = 0;
                for (int k = i1; k <= i2; k++) {
                    neck = Math.max(neck, bars.get(k).high().doubleValue());
                }
                // 今日首次以≥1%幅度站上颈线
                if (close >= neck * 1.01
                        && bars.get(last - 1).close().doubleValue() < neck * 1.01) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * R4 双底突破置信度 0-100:
     * - 量比贡献: (volRatio - 1.8) * 15, 上限 30
     * - 底部深度贡献: (1 - depth) * 40, depth = (min(l1,l2) - rLo) / band
     * - 突破幅度贡献: (close - neck) / neck * 100, 上限 30
     * - 两底相近度贡献: (0.03 - diff) / 0.03 * 10, 上限 10
     */
    static double doubleBottomConfidence(List<? extends KLineBar> bars) {
        int n = bars.size();
        int last = n - 1;
        double volRatio = AiguPrimitives.volRatio(bars, last, 20);
        double rLo = Double.MAX_VALUE, rHi = 0;
        for (int k = Math.max(0, last - 119); k <= last; k++) {
            rLo = Math.min(rLo, bars.get(k).low().doubleValue());
            rHi = Math.max(rHi, bars.get(k).high().doubleValue());
        }
        double band = rHi - rLo;
        double close = bars.get(last).close().doubleValue();

        // 寻找双底并计算置信度
        for (int i2 = last - 4; i2 >= Math.max(last - 40, 12); i2--) {
            for (int i1 = i2 - 10; i1 >= Math.max(last - 60, 2); i1--) {
                double l1 = bars.get(i1).low().doubleValue();
                double l2 = bars.get(i2).low().doubleValue();
                double diff = Math.abs(l1 - l2) / Math.min(l1, l2);
                if (diff > 0.03) continue;
                double depth = band > 0 ? (Math.min(l1, l2) - rLo) / band : 0.5;
                if (depth > 0.40) continue;
                double neck = 0;
                for (int k = i1; k <= i2; k++) {
                    neck = Math.max(neck, bars.get(k).high().doubleValue());
                }
                if (close >= neck * 1.01 && bars.get(last - 1).close().doubleValue() < neck * 1.01) {
                    double conf = 0;
                    conf += Math.min(30, (volRatio - 1.8) * 15);           // 量比贡献
                    conf += Math.min(40, (1 - depth) * 40);                // 底部深度贡献(越低越好)
                    conf += Math.min(30, (close - neck) / neck * 100);     // 突破幅度贡献
                    conf += Math.min(10, (0.03 - diff) / 0.03 * 10);      // 两底相近度贡献
                    return Math.max(0, Math.min(100, conf));
                }
            }
        }
        return 0;
    }

    // ═══════════════════════════════════════════════════
    // R8 缩量下跌健康释放 + 止跌确认
    // ═══════════════════════════════════════════════════

    /**
     * 昨日: 收盘创20日新低 且 成交量接近20日最低(≤1.2×, 空头充分释放);
     * 今日: 收阳确认。前提: 前20日跌幅≥8%(释放要有幅度, 阴跌不算)。
     */
    static boolean healthyExhaust(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 42) return false;
        int y = n - 2;
        KLineBar yb = bars.get(y);
        double low20 = Double.MAX_VALUE, minVol = Long.MAX_VALUE;
        for (int k = y - 19; k <= y; k++) {
            low20 = Math.min(low20, bars.get(k).close().doubleValue());
            minVol = Math.min(minVol, bars.get(k).volume());
        }
        // 前20日跌幅 ≥8%
        double drop = (yb.close().doubleValue()
            - bars.get(y - 19).close().doubleValue())
            / bars.get(y - 19).close().doubleValue();
        if (drop > -0.08) return false;
        boolean newLow = yb.close().doubleValue() <= low20;
        boolean volDry = yb.volume() <= minVol * 1.2;
        if (!newLow || !volDry) return false;
        KLineBar today = bars.get(n - 1);
        return today.close().compareTo(today.open()) > 0;
    }

    /**
     * R8 缩量见底置信度 0-100:
     * - 跌幅贡献: (|drop| - 0.08) * 200, 上限 40
     * - 量能萎缩贡献: (1 - volRatio20) * 30, volRatio20 = ybVol / avgVol20
     * - 收阳强度贡献: (todayClose - todayOpen) / todayOpen * 100, 上限 30
     * - 价量背离贡献: 价格新低+量能萎缩=强背离, 上限 30
     */
    static double healthyExhaustConfidence(List<? extends KLineBar> bars) {
        int n = bars.size();
        int y = n - 2;
        KLineBar yb = bars.get(y);
        double low20 = Double.MAX_VALUE, minVol = Long.MAX_VALUE;
        double sumVol = 0;
        for (int k = y - 19; k <= y; k++) {
            low20 = Math.min(low20, bars.get(k).close().doubleValue());
            minVol = Math.min(minVol, bars.get(k).volume());
            sumVol += bars.get(k).volume();
        }
        double avgVol20 = sumVol / 20;
        double drop = (yb.close().doubleValue()
            - bars.get(y - 19).close().doubleValue())
            / bars.get(y - 19).close().doubleValue();
        double volRatio20 = avgVol20 > 0 ? yb.volume() / avgVol20 : 1;

        KLineBar today = bars.get(n - 1);
        double todayBody = today.close().doubleValue() - today.open().doubleValue();
        double todayOpen = today.open().doubleValue();
        double upPct = todayOpen > 0 ? todayBody / todayOpen : 0;

        double conf = 0;
        conf += Math.min(40, (Math.abs(drop) - 0.08) * 200);           // 跌幅贡献
        conf += Math.min(30, (1 - Math.min(1, volRatio20)) * 30);      // 量能萎缩贡献
        conf += Math.min(30, upPct * 100);                             // 收阳强度贡献
        // 价量背离: 价格新低+量能萎缩=强背离
        if (yb.close().doubleValue() <= low20 && yb.volume() <= minVol * 1.2) {
            conf += 30;
        }
        return Math.max(0, Math.min(100, conf));
    }

    // ═══════════════════════════════════════════════════
    // 高频形态: 头肩底 / 黄金坑 / 多头突出部 / 加速见顶底
    // ═══════════════════════════════════════════════════

    /** 加速耗尽状态。 */
    public enum Exhaustion { NONE, TOP, BOTTOM }

    /**
     * 加速见顶/见底(弧线加速+放量):
     * <ul>
     *   <li>TOP: 高位(区间上沿35%)+近10日涨幅≥12%且斜率≥1.8×前20日 → 多头耗尽</li>
     *   <li>BOTTOM: 低位(区间下沿35%)+近10日跌幅≥10%且斜率≤1.8×前20日
     *       +近5日现量能高潮(≥1.8x) → 空头最后一击</li>
     * </ul>
     */
    public static Exhaustion acceleration(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 32) return Exhaustion.NONE;
        double close = bars.get(n - 1).close().doubleValue();
        // 区间位置(120日)
        double lo = Double.MAX_VALUE, hi = 0;
        for (int k = Math.max(0, n - 120); k < n; k++) {
            lo = Math.min(lo, bars.get(k).low().doubleValue());
            hi = Math.max(hi, bars.get(k).high().doubleValue());
        }
        double pos = hi > lo ? (close - lo) / (hi - lo) : 0.5;
        double ret10 = close / bars.get(n - 11).close().doubleValue() - 1;
        double retPrior = bars.get(n - 11).close().doubleValue()
            / bars.get(n - 31).close().doubleValue() - 1;
        double vol10 = 0, volPrior = 0;
        for (int k = n - 10; k < n; k++) vol10 += bars.get(k).volume();
        vol10 /= 10;
        for (int k = n - 30; k < n - 10; k++) volPrior += bars.get(k).volume();
        volPrior /= 20;

        if (pos > 0.65 && ret10 >= 0.12 && ret10 >= Math.max(retPrior, 0.02) * 1.8
                && vol10 > volPrior) {
            return Exhaustion.TOP;
        }
        if (pos < 0.35 && ret10 <= -0.10 && ret10 <= Math.min(retPrior, -0.02) * 1.8) {
            double maxVol5 = 0;
            for (int k = n - 5; k < n; k++) {
                maxVol5 = Math.max(maxVol5,
                    AiguPrimitives.volRatio(bars, k, 20));
            }
            if (maxVol5 >= 1.8) return Exhaustion.BOTTOM;
        }
        return Exhaustion.NONE;
    }

    /**
     * 头肩底 — 只做"数得清"的形态:
     * 近90日内三谷 i1&lt;ih&lt;i2, 头低于双肩≥3%, 双肩相差≤5%,
     * 两肩峰构成的颈线近水平(峰差≤6%), 今日放量(≥1.8x)首次以≥2%幅度站上颈线。
     */
    static boolean headShouldersBottom(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 92) return false;
        int last = n - 1;
        if (AiguPrimitives.volRatio(bars, last, 20) < 1.8) return false;
        double close = bars.get(last).close().doubleValue();

        for (int ih = last - 6; ih >= Math.max(last - 80, 14); ih--) {
            double headLow = troughLow(bars, ih);
            for (int i2 = ih + 5; i2 <= last - 3; i2++) {
                for (int i1 = Math.max(ih - 40, 4); i1 <= ih - 5; i1++) {
                    double l1 = troughLow(bars, i1), l2 = troughLow(bars, i2);
                    double h = headLow(bars, ih);
                    // 头低于双肩≥3%
                    if (h > Math.min(l1, l2) * 0.97) continue;
                    // 双肩对称 ≤5%
                    if (Math.abs(l1 - l2) / Math.min(l1, l2) > 0.05) continue;
                    // 两谷间峰 = 颈线锚点, 颈线近水平(峰差≤6%)
                    double pL = peakHigh(bars, i1, ih);
                    double pR = peakHigh(bars, ih, i2);
                    if (pL <= 0 || pR <= 0) continue;
                    if (Math.abs(pL - pR) / Math.min(pL, pR) > 0.06) continue;
                    // 右肩量能须萎缩(艾古: 缩量右底) — 头部恐慌量 > 右肩量×1.1
                    double volHead = avgVol(bars, ih - 2, ih + 2);
                    double volRight = avgVol(bars, i2 - 2, i2 + 2);
                    if (volRight > volHead * 0.9) continue;
                    double neck = (pL + pR) / 2;
                    // 今日首次以≥2%幅度站上颈线
                    if (close >= neck * 1.02
                            && bars.get(last - 1).close().doubleValue() < neck * 1.02) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 局部谷值判定: bar[i] 的最低价为前后各3根内最低。 */
    private static boolean isTrough(List<? extends KLineBar> bars, int i) {
        double low = bars.get(i).low().doubleValue();
        for (int k = Math.max(0, i - 3); k <= Math.min(bars.size() - 1, i + 3); k++) {
            if (bars.get(k).low().doubleValue() < low) return false;
        }
        return true;
    }

    private static double troughLow(List<? extends KLineBar> bars, int i) {
        return isTrough(bars, i) ? bars.get(i).low().doubleValue() : Double.MAX_VALUE;
    }

    private static double headLow(List<? extends KLineBar> bars, int i) {
        return isTrough(bars, i) ? bars.get(i).low().doubleValue() : Double.MAX_VALUE;
    }

    /** [from,to] 内最高价(颈线锚点)。 */
    private static double peakHigh(List<? extends KLineBar> bars, int from, int to) {
        double hi = 0;
        for (int k = from; k <= to; k++) {
            hi = Math.max(hi, bars.get(k).high().doubleValue());
        }
        return hi;
    }

    /** [from,to] 内均量(边界截断)。 */
    private static double avgVol(List<? extends KLineBar> bars, int from, int to) {
        from = Math.max(0, from);
        to = Math.min(bars.size() - 1, to);
        double sum = 0;
        for (int k = from; k <= to; k++) sum += bars.get(k).volume();
        return sum / Math.max(1, to - from + 1);
    }

    /**
     * 黄金坑 — 恐慌挖坑后快速收复:
     * 近30日内坑底相对前高回撤≥10%(15根内到达), 坑底附近放量≥1.5x,
     * 挖坑前不在下跌趋势(bias60≥-3%), 今日已收复坑深≥50%。
     */
    static boolean goldenPit(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 62) return false;
        // 挖坑前趋势健康
        if (AiguPrimitives.bias(bars, n - 1, 60) < -0.03) return false;

        for (int m = n - 2; m >= n - 31 && m >= 20; m--) {
            if (!isTrough(bars, m)) continue;
            double pitLow = bars.get(m).low().doubleValue();
            // 前高与到坑速度
            double refHigh = 0;
            int refIdx = m;
            for (int k = Math.max(0, m - 20); k <= m; k++) {
                if (bars.get(k).high().doubleValue() > refHigh) {
                    refHigh = bars.get(k).high().doubleValue();
                    refIdx = k;
                }
            }
            if (refHigh <= 0 || m - refIdx > 8) continue;      // 挖坑要快
            double depth = (refHigh - pitLow) / refHigh;
            if (depth < 0.12) continue;
            // 坑底附近恐慌放量
            boolean panicVol = false;
            for (int k = Math.max(m - 2, 20); k <= Math.min(m + 2, n - 1); k++) {
                if (AiguPrimitives.volRatio(bars, k, 20) >= 1.8) { panicVol = true; break; }
            }
            if (!panicVol) continue;
            // 快速收复: 坑底后≤14根内已收复≥55%
            if (n - 1 - m > 14) continue;
            double close = bars.get(n - 1).close().doubleValue();
            if (close < pitLow + 0.55 * (refHigh - pitLow)) continue;
            // 站上MA20
            return AiguPrimitives.bias(bars, n - 1, 20) > -0.01;
        }
        return false;
    }

    /**
     * 多头突出部 — 窄箱缩量僵局被放量打破。
     * 与 R1 宽箱放量滞涨相反: 前20日箱宽 4-12%, 箱内量能萎缩(vol5&lt;vol60),
     * 今日放量(≥1.5x)收盘突出箱顶。
     */
    static boolean bullProtrusion(List<? extends KLineBar> bars) {
        int n = bars.size();
        if (n < 32) return false;
        var box = AiguPrimitives.box(bars, n - 1, 20);
        if (box == null || box.width() < 0.03 || box.width() > 0.12) return false;
        // 箱内量能萎缩: 突破日不计入(其放量是信号本身)
        double volInBox = 0;
        for (int k = n - 11; k <= n - 2; k++) volInBox += bars.get(k).volume();
        volInBox /= 10;
        double vol60 = 0;
        for (int k = Math.max(0, n - 60); k < n; k++) vol60 += bars.get(k).volume();
        vol60 /= Math.min(60, n);
        if (vol60 <= 0 || volInBox >= vol60) return false; // 箱内必须缩量
        KLineBar today = bars.get(n - 1);
        if (AiguPrimitives.volRatio(bars, n - 1, 20) < 1.5) return false;
        return today.close().doubleValue() > box.high()
            && today.close().compareTo(today.open()) > 0;
    }

    /** 加速赶底首稳 — BOTTOM 状态出现在近5日内, 今日止跌收阳且缩量。 */
    static boolean accelBottomBounce(List<? extends KLineBar> bars) {
        int n = bars.size();
        boolean recentBottom = false;
        for (int k = n - 5; k < n; k++) {
            var sub = bars.subList(0, k + 1);
            if (acceleration(sub) == Exhaustion.BOTTOM) { recentBottom = true; break; }
        }
        if (!recentBottom) return false;
        KLineBar today = bars.get(n - 1);
        boolean upDay = today.close().compareTo(today.open()) > 0;
        boolean volDrying = AiguPrimitives.volRatio(bars, n - 1, 20) < 1.2;
        return upDay && volDrying;
    }

    /**
     * R1 震荡放量盘整 = 多头不利: 近15日箱体宽(&gt;12%), 振幅大且近5日均量为60日1.2倍以上,
     * 价格仍在箱体内滞涨 → 回避("突破即末路")。
     */
    static boolean bearishCongestion(List<? extends KLineBar> bars) {
        int n = bars.size();
        var box = AiguPrimitives.box(bars, n - 1, 15);
        if (box == null || box.width() <= 0.12) return false;
        double vol5 = 0, vol60 = 0;
        for (int k = n - 5; k < n; k++) vol5 += bars.get(k).volume();
        vol5 /= 5;
        for (int k = Math.max(0, n - 60); k < n; k++) vol60 += bars.get(k).volume();
        vol60 /= Math.min(60, n);
        if (vol60 <= 0 || vol5 / vol60 <= 1.2) return false;
        double close = bars.get(n - 1).close().doubleValue();
        // 滞涨: 未有效突破箱体上沿(收盘 &lt; U×0.99)
        return close < box.high() * 0.99 && close > box.low();
    }

    /** 空头逆击否决: 最近3根内出现"走势极好+放量不涨"(多头陷阱)。 */
    static boolean bearishStrike(List<? extends KLineBar> bars) {
        var result = new CounterStrikeDetector().detect(bars);
        if (!result.hasActiveSignal()) return false;
        int n = bars.size();
        var s = result.latestSignal();
        return s.type() == CounterStrikeDetector.StrikeType.BEARISH
            && n - 1 - s.barIndex() <= 3;
    }
}
