package com.jujin.harness.market.indicator;

import com.jujin.harness.market.KLineBar;
import java.util.ArrayList;
import java.util.List;

/**
 * 艾古量化基元 — 理论公理的可计算原子量（框架第一层，不含任何买卖判断）。
 *
 * <p>与 {@link AiguSignalDetector} 的边界：本类只回答"现在是什么状态"，
 * 不回答"该不该买"。规则层见 {@link AiguRules}。
 *
 * <ul>
 *   <li><b>量比</b>：当日量 / 前N日均量（&gt;1.5 放量，&lt;0.7 缩量）</li>
 *   <li><b>RSI / 乖离</b>：超买超卖</li>
 *   <li><b>获利盘比例 P</b>：换手衰减筹码模型——当前价下方的筹码占比，
 *       P→1 表示人人获利 = 抛压最大（公理一）</li>
 *   <li><b>盘整箱体</b>：区间 [L,U] 与相对宽度</li>
 *   <li><b>抛压地图</b>：量能分布——上方套牢盘 / 下方获利盘，供路线侦察</li>
 *   <li><b>波浪</b>：只数"无争议可数清"的摆动（minSwing 以上），模糊的不算浪</li>
 * </ul>
 */
public final class AiguPrimitives {

    private AiguPrimitives() {}

    // ═══════════════════════════════════════════════════════════
    // 量价基础
    // ═══════════════════════════════════════════════════════════

    /** bars[i] 相对前 period 根均量的量比。 */
    public static double volRatio(List<? extends KLineBar> bars, int i, int period) {
        double vol = bars.get(i).volume();
        if (vol <= 0) return 0;
        double sum = 0;
        int count = 0;
        for (int k = Math.max(0, i - period); k < i; k++) {
            sum += bars.get(k).volume();
            count++;
        }
        double avg = count > 0 ? sum / count : 1;
        return avg > 0 ? vol / avg : 0;
    }

    /** [from,to] 区间均量（边界截断）。 */
    public static double avgVolume(List<? extends KLineBar> bars, int from, int to) {
        from = Math.max(0, from);
        to = Math.min(bars.size() - 1, to);
        if (to < from) return 0;
        double sum = 0;
        for (int k = from; k <= to; k++) sum += bars.get(k).volume();
        return sum / (to - from + 1);
    }

    /** Wilder RSI。 */
    public static double rsi(List<? extends KLineBar> bars, int i, int n) {
        if (i < n) return 50;
        double gain = 0, loss = 0;
        for (int k = i - n + 1; k <= i; k++) {
            double chg = bars.get(k).close().doubleValue()
                - bars.get(k - 1).close().doubleValue();
            if (chg > 0) gain += chg; else loss -= chg;
        }
        if (loss == 0) return gain == 0 ? 50 : 100;
        double rs = (gain / n) / (loss / n);
        return 100 - 100 / (1 + rs);
    }

    /** 乖离率：收盘价 / N日均线 − 1。 */
    public static double bias(List<? extends KLineBar> bars, int i, int maN) {
        if (i < maN - 1) return 0;
        double sum = 0;
        for (int k = i - maN + 1; k <= i; k++) sum += bars.get(k).close().doubleValue();
        double ma = sum / maN;
        return ma > 0 ? bars.get(i).close().doubleValue() / ma - 1 : 0;
    }

    /** ATR（真实波幅均值）。 */
    public static double atr(List<? extends KLineBar> bars, int i, int n) {
        if (i < 1) return 0;
        double sum = 0;
        int cnt = 0;
        for (int k = Math.max(1, i - n + 1); k <= i; k++) {
            double h = bars.get(k).high().doubleValue();
            double l = bars.get(k).low().doubleValue();
            double pc = bars.get(k - 1).close().doubleValue();
            double tr = Math.max(h - l, Math.max(Math.abs(h - pc), Math.abs(l - pc)));
            sum += tr;
            cnt++;
        }
        return cnt > 0 ? sum / cnt : 0;
    }

    /** 价格位置 0..1：收盘价在最近 lookback 根收盘价区间中的位置。 */
    public static double pricePosition(List<? extends KLineBar> bars, int i, int lookback) {
        int start = Math.max(0, i - lookback + 1);
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int k = start; k <= i; k++) {
            double c = bars.get(k).close().doubleValue();
            if (c > 0) { lo = Math.min(lo, c); hi = Math.max(hi, c); }
        }
        if (hi <= lo) return 0.5;
        return Math.max(0, Math.min(1, (bars.get(i).close().doubleValue() - lo) / (hi - lo)));
    }

    // ═══════════════════════════════════════════════════════════
    // 公理一：获利盘比例 P（换手衰减筹码模型）
    // ═══════════════════════════════════════════════════════════

    /**
     * 获利盘比例 P ∈ [0,1]：最近 {@code lookback} 根K线的成交量按半衰期
     * {@code halfLife} 指数衰减后，成本低于当前收盘价的筹码权重占比。
     *
     * <p><b>模型假设</b>（写清楚，避免被当成精确筹码）：
     * <ol>
     *   <li>每根K线的成交量视为当日换手筹码，成本取当日 VWAP（amount/volume），
     *       无成交额时取典型价 (H+L+C)/3</li>
     *   <li>越久远的筹码权重越低：{@code 0.5^(age/halfLife)}，近似换手衰减；
     *       没有流通股本数据，用半衰期代替精确换手率</li>
     *   <li>P=1 表示区间内全部筹码都在当前价下方获利——公理一：
     *       所有人获利 = 抛压最大</li>
     * </ol>
     *
     * @param lookback  筹码窗口（默认 120 根）
     * @param halfLife  半衰期（默认 40 根 ≈ 8 周）
     */
    public static double profitRatio(List<? extends KLineBar> bars, int i,
                                     int lookback, double halfLife) {
        if (i < 0 || bars.isEmpty()) return 0;
        double price = bars.get(i).close().doubleValue();
        if (price <= 0) return 0;
        int start = Math.max(0, i - lookback + 1);
        double total = 0, below = 0;
        double decay = halfLife > 0 ? halfLife : 40;
        for (int k = start; k <= i; k++) {
            double vol = bars.get(k).volume();
            if (vol <= 0) continue;
            double w = vol * Math.pow(0.5, (i - k) / decay);
            total += w;
            if (costOf(bars.get(k)) < price) below += w;
        }
        return total > 0 ? below / total : 0;
    }

    /**
     * 上方套牢盘占比（按K线成本近似）：最近 {@code lookback} 根K线中，
     * 成本（VWAP/典型价）高于当前收盘价的成交量占比。
     *
     * <p>O(lookback)、零对象分配 — 供 FactorEngine 在全市场批量评分里调用；
     * 与 {@link #pressure} 的 {@code overheadRatio} 同一口径，后者只是多了 HVN 细节。
     */
    public static double overheadRatio(List<? extends KLineBar> bars, int i, int lookback) {
        if (i < 0 || bars.isEmpty()) return 0;
        double price = bars.get(i).close().doubleValue();
        if (price <= 0) return 0;
        int start = Math.max(0, i - lookback + 1);
        double total = 0, above = 0;
        for (int k = start; k <= i; k++) {
            double vol = bars.get(k).volume();
            if (vol <= 0) continue;
            total += vol;
            if (costOf(bars.get(k)) > price) above += vol;
        }
        return total > 0 ? above / total : 0;
    }

    /**
     * 近距离上方套牢压力 ∈ [0,1]：只看当前价上方 {@code bandPct} 价格带内的筹码，
     * 按距离线性衰减后占总成交量的比例。
     *
     * <p>与 {@link #overheadRatio}（全部上方筹码占比）的区别：后者与 P 完全互补，
     * 作为第二个因子会与 CHIP_PROFIT 共线；本方法只惩罚"头顶近处"的密集成交区，
     * 对应原文"若上方密集成交区获利盘巨大且近，则回避"。O(lookback)、零对象分配。
     */
    public static double overheadPressure(List<? extends KLineBar> bars, int i,
                                          int lookback, double bandPct) {
        if (i < 0 || bars.isEmpty() || bandPct <= 0) return 0;
        double price = bars.get(i).close().doubleValue();
        if (price <= 0) return 0;
        int start = Math.max(0, i - lookback + 1);
        double total = 0, near = 0;
        for (int k = start; k <= i; k++) {
            double vol = bars.get(k).volume();
            if (vol <= 0) continue;
            total += vol;
            double cost = costOf(bars.get(k));
            if (cost <= price) continue;
            double dist = (cost - price) / price;
            if (dist < bandPct) near += vol * (1 - dist / bandPct);
        }
        return total > 0 ? near / total : 0;
    }

    /**
     * 当根K线的成本代理：VWAP（有成交额）否则典型价。
     *
     * <p><b>量单位混用</b>（2026-11-25 实库核对）：A 股多数源 volume 是"手"（100股），
     * `amount/volume` 会是真实价格的 100 倍；但 688981 等个别源是"股"，比值正好是价格。
     * 直接用 amount/volume 会让这些K线的成本变成 100 倍 → P 恒为 0、上方套牢恒为 100%。
     * VWAP 不可能偏离典型价 5 倍，用这个上界识别"手"并除以 100。
     */
    private static double costOf(KLineBar b) {
        double amount = b.amount().doubleValue();
        long vol = b.volume();
        double typical = (b.high().doubleValue() + b.low().doubleValue()
            + b.close().doubleValue()) / 3;
        if (amount > 0 && vol > 0) {
            double vwap = amount / vol;
            if (typical > 0 && vwap > typical * 5) vwap /= 100;
            return vwap;
        }
        return typical;
    }

    // ═══════════════════════════════════════════════════════════
    // 公理三：多空兵力部署（抛压地图）
    // ═══════════════════════════════════════════════════════════

    /**
     * 抛压地图 — 用历史量能分布近似"多空兵力部署"。
     *
     * @param overheadRatio      当前价上方筹码占总量比例（套牢盘厚度）
     * @param nearestHvnPrice    最近的上方高量节点价（0 = 上方无 HVN）
     * @param nearestHvnDistance 最近上方 HVN 距当前价的比例（0.05 = 高 5%）
     * @param nearestHvnShare    该 HVN 成交量占总量比例
     * @param belowRatio         当前价下方筹码比例（获利盘厚度）
     */
    public record Pressure(
        double currentPrice,
        double overheadRatio,
        double belowRatio,
        double nearestHvnPrice,
        double nearestHvnDistance,
        double nearestHvnShare,
        boolean valid
    ) {
        public static Pressure invalid(double price) {
            return new Pressure(price, 0, 0, 0, 0, 0, false);
        }
    }

    /**
     * 构建抛压地图。量能分布见 {@link VolumeProfileEngine}（默认 30 桶、250 日窗口）。
     *
     * <p>语义：上方 HVN = 套牢盘集结（空头藏身之处），价格接近时若不能放量吃掉，
     * 就是"路线侦察"要回避的位置；下方 HVN = 获利盘集结（潜在回吐来源）。
     */
    public static Pressure pressure(List<? extends KLineBar> bars, int i, int lookback) {
        double price = i >= 0 && i < bars.size() ? bars.get(i).close().doubleValue() : 0;
        if (i < 59 || price <= 0) return Pressure.invalid(price);
        int from = Math.max(0, i + 1 - Math.max(lookback, 60));
        var sub = bars.subList(from, i + 1);
        var profile = new VolumeProfileEngine().build(sub);
        if (!profile.isValid()) return Pressure.invalid(price);

        double total = 0;
        double nearest = Double.MAX_VALUE, nearestShare = 0;
        for (var lvl : profile.levels()) {
            double mid = (lvl.priceBottom() + lvl.priceTop()) / 2;
            total += lvl.volume();
            // 最近的上方 HVN（排除与现价同一桶的噪音，要求至少高 1%）
            if (mid > price && lvl.isHVN() && mid >= price * 1.01 && mid < nearest) {
                nearest = mid;
            }
        }
        if (total <= 0) return Pressure.invalid(price);
        // 套牢盘占比走成本近似：与 FactorEngine 的 OVERHEAD_PRESSURE 完全同口径，
        // 且不用为 30 个价格桶逐个判断（批量评分每只股票都要算）。
        double overhead = overheadRatio(bars, i, lookback);
        double below = 1 - overhead;
        double nearestDist = 0;
        if (nearest != Double.MAX_VALUE) {
            nearestDist = nearest / price - 1;
            for (var lvl : profile.levels()) {
                double mid = (lvl.priceBottom() + lvl.priceTop()) / 2;
                if (Math.abs(mid - nearest) < 1e-9) {
                    nearestShare = lvl.volume() / total;
                    break;
                }
            }
        } else {
            nearest = 0;
        }
        return new Pressure(price, overhead, below,
            nearest, nearestDist, nearestShare, true);
    }

    // ═══════════════════════════════════════════════════════════
    // 公理三：波浪（只数数得清的浪）
    // ═══════════════════════════════════════════════════════════

    /** 一段摆动：from → to；down=true 表示下跌段。 */
    public record WaveLeg(int fromIndex, int toIndex,
                          double fromPrice, double toPrice, boolean down) {
        public double changePct() { return fromPrice > 0 ? toPrice / fromPrice - 1 : 0; }
        public int bars() { return Math.max(0, toIndex - fromIndex); }
    }

    /**
     * 波浪计数结果。
     *
     * @param clear         摆动序列无歧义（每段都 ≥ minSwing，且交替成立）
     * @param threeWaveDown 清晰的五段结构：跌-弹-跌-弹-跌，低点递降、高点递降
     * @param threeWaveUp   镜像：涨-回-涨-回-涨
     * @param lastPivotIndex 最后一转折点索引
     */
    public record WaveCount(boolean clear, boolean threeWaveDown, boolean threeWaveUp,
                            List<WaveLeg> legs, int lastPivotIndex, double lastPivotPrice,
                            String note) {
        public static WaveCount unclear(String note) {
            return new WaveCount(false, false, false, List.of(), -1, 0, note);
        }
    }

    /**
     * ZigZag 波浪计数 — 只把幅度 ≥ {@code minSwing} 的摆动记为一段。
     * 小于阈值的抖动不产生新段，也就不会凭空"数出"浪 —— 对应原文
     * "模糊数浪直接丢弃"。
     *
     * @param lookback 波浪窗口（默认 120 根）
     * @param minSwing 最小摆动幅度（默认 5%）
     */
    public static WaveCount waveCount(List<? extends KLineBar> bars, int i,
                                      int lookback, double minSwing) {
        if (i < 10) return WaveCount.unclear("数据不足");
        int start = Math.max(0, i - lookback + 1);
        double swing = Math.max(0.01, minSwing);

        // 摆动转折点：dir=+1 向上段，dir=-1 向下段
        var pivotIdx = new ArrayList<Integer>();
        var pivotPrice = new ArrayList<Double>();
        double extremePrice = bars.get(start).close().doubleValue();
        int extremeIdx = start;
        int dir = 0;

        for (int k = start + 1; k <= i; k++) {
            double h = bars.get(k).high().doubleValue();
            double l = bars.get(k).low().doubleValue();
            if (dir == 0) {
                if (h >= extremePrice * (1 + swing) || l <= extremePrice * (1 - swing)) {
                    // 起始极值也要成为第一个转折点，否则第一段（如 20→18）会丢
                    pivotIdx.add(extremeIdx);
                    pivotPrice.add(extremePrice);
                    dir = h >= extremePrice * (1 + swing) ? 1 : -1;
                    extremePrice = dir == 1 ? h : l;
                    extremeIdx = k;
                }
                continue;
            }
            if (dir == 1) {
                if (h > extremePrice) { extremePrice = h; extremeIdx = k; }
                else if (l <= extremePrice * (1 - swing)) {
                    pivotIdx.add(extremeIdx); pivotPrice.add(extremePrice);
                    dir = -1; extremePrice = l; extremeIdx = k;
                }
            } else {
                if (l < extremePrice) { extremePrice = l; extremeIdx = k; }
                else if (h >= extremePrice * (1 + swing)) {
                    pivotIdx.add(extremeIdx); pivotPrice.add(extremePrice);
                    dir = 1; extremePrice = h; extremeIdx = k;
                }
            }
        }
        // 当前运行中的极值作为临时末段端点（第三浪末端正在形成时也要能数出来）
        if (dir != 0) {
            pivotIdx.add(extremeIdx);
            pivotPrice.add(extremePrice);
        }
        if (pivotIdx.size() < 4) {
            return WaveCount.unclear("摆动不足 " + pivotIdx.size() + " 段");
        }

        var legs = new ArrayList<WaveLeg>();
        for (int k = 1; k < pivotIdx.size(); k++) {
            double a = pivotPrice.get(k - 1);
            double b = pivotPrice.get(k);
            legs.add(new WaveLeg(pivotIdx.get(k - 1), pivotIdx.get(k), a, b, b < a));
        }

        // 清晰性：每段幅度都达到阈值（ZigZag 本身保证），且相邻段方向交替成立
        boolean alternate = true;
        for (int k = 1; k < legs.size(); k++) {
            if (legs.get(k).down() == legs.get(k - 1).down()) alternate = false;
        }
        boolean clear = alternate && legs.stream()
            .allMatch(l -> Math.abs(l.changePct()) >= swing * 0.99);

        boolean threeDown = clear && legs.size() >= 5 && matchesThreeWave(legs, true);
        boolean threeUp = clear && legs.size() >= 5 && matchesThreeWave(legs, false);
        String note = clear ? "清晰 " + legs.size() + " 段" : "摆动序列有歧义";
        return new WaveCount(clear, threeDown, threeUp, List.copyOf(legs),
            pivotIdx.get(pivotIdx.size() - 1), pivotPrice.get(pivotPrice.size() - 1), note);
    }

    /** 末五段是否为 跌-弹-跌-弹-跌（或镜像）。 */
    private static boolean matchesThreeWave(List<WaveLeg> legs, boolean downFirst) {
        int n = legs.size();
        WaveLeg l1 = legs.get(n - 5), l2 = legs.get(n - 4), l3 = legs.get(n - 3),
                l4 = legs.get(n - 2), l5 = legs.get(n - 1);
        if (l1.down() != downFirst || l3.down() != downFirst || l5.down() != downFirst) return false;
        if (l2.down() == downFirst || l4.down() == downFirst) return false;
        if (downFirst) {
            // 低点递降 + 反弹高点递降
            if (!(l1.toPrice() > l3.toPrice() && l3.toPrice() > l5.toPrice())) return false;
            if (!(l2.toPrice() > l4.toPrice())) return false;
            // 末端斜率递减（第三浪不比第一浪更陡）
            return Math.abs(l5.changePct()) <= Math.abs(l1.changePct()) * 1.05;
        }
        if (!(l1.toPrice() < l3.toPrice() && l3.toPrice() < l5.toPrice())) return false;
        if (!(l2.toPrice() < l4.toPrice())) return false;
        return Math.abs(l5.changePct()) <= Math.abs(l1.changePct()) * 1.05;
    }

    // ═══════════════════════════════════════════════════════════
    // 箱体
    // ═══════════════════════════════════════════════════════════

    /**
     * 盘整箱体 — 最近 lookback 根（不含当日）的 [L,U] 与宽度占比。
     *
     * @return null 当窗口不足；width=(U−L)/mid
     */
    public record Box(double low, double high, double width) {}

    public static Box box(List<? extends KLineBar> bars, int endIdx, int lookback) {
        int start = Math.max(0, endIdx - lookback);
        if (endIdx - start < 5) return null;
        double L = Double.MAX_VALUE, U = 0;
        for (int k = start; k < endIdx; k++) {
            L = Math.min(L, bars.get(k).low().doubleValue());
            U = Math.max(U, bars.get(k).high().doubleValue());
        }
        double mid = (L + U) / 2;
        return new Box(L, U, mid > 0 ? (U - L) / mid : 0);
    }
}
