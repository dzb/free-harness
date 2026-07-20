package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * 量能分布引擎 — 对历史日K线计算每个价格区间的累计成交量(≈筹码分布),
 * 输出 POC(最拥挤价位)、VAH/VAL(价值区间)、HVN(高量节点)。
 *
 * <p>用于定位艾古理论中的"空头藏身之处":
 * <ul>
 *   <li>当前价上方 HVN = 套牢盘集结区</li>
 *   <li>当前价下方 HVN = 获利盘集结区</li>
 *   <li>价格再次经过 HVN 时缩量 = 空头已被消耗(阴消→阳现)</li>
 * </ul>
 *
 * <p>算法: 将价格区间分为 N 个桶(默认30桶), 每根K线的成交量
 * 均匀分配在其 high-low 区间内的所有桶上, 最后累计。
 */
public final class VolumeProfileEngine {

    private static final int DEFAULT_BUCKETS = 30;
    private static final double VALUE_AREA_PCT = 0.68; // 价值区间占比68%

    /** 单个价格层的累计成交量。 */
    public record Level(
        double priceBottom,    // 该层价格下限
        double priceTop,       // 该层价格上限
        double volume,         // 累计成交量
        boolean isHVN,         // 高量节点(volume > avg * 1.2)
        boolean isLVN          // 低量节点(volume < avg * 0.5)
    ) {}

    /** 量能分布全景。 */
    public record VolumeProfile(
        double poc,                     // Point of Control (最拥挤价)
        double vah,                     // Value Area High
        double val,                     // Value Area Low
        double currentPrice,            // 当前价
        List<Level> levels,             // 所有价格层(按priceBottom升序)
        double avgVolumePerLevel,       // 平均每层成交量
        boolean isValid                 // 是否有效(数据足够)
    ) {}

    /**
     * 从日K线构建量能分布。
     * @param bars 日K线列表(至少60根)
     * @param bucketCount 价格桶数(默认30)
     */
    public VolumeProfile build(List<? extends KLineBar> bars, int bucketCount) {
        if (bars == null || bars.size() < 60) {
            return emptyProfile();
        }

        // 250日价格范围
        double hi = 0, lo = Double.MAX_VALUE;
        int n = bars.size();
        for (int i = Math.max(0, n - 250); i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > 0) { hi = Math.max(hi, h); lo = Math.min(lo, l); }
        }
        if (hi <= lo) return emptyProfile();

        double range = hi - lo;
        double step = range / bucketCount;
        if (step <= 0) return emptyProfile();

        // 桶: key=桶索引(0..bucketCount-1), value=累计成交量
        TreeMap<Integer, Double> buckets = new TreeMap<>();
        for (int i = 0; i < bucketCount; i++) buckets.put(i, 0.0);

        // 累计每根K线的成交量到对应价格桶
        for (var bar : bars) {
            double barHigh = bar.high().doubleValue();
            double barLow = bar.low().doubleValue();
            double barVol = bar.volume();
            if (barHigh <= 0 || barVol <= 0) continue;

            // 该K线覆盖哪些桶
            int firstBucket = Math.max(0, (int) ((barLow - lo) / step));
            int lastBucket = Math.min(bucketCount - 1, (int) ((barHigh - lo) / step));
            if (lastBucket < firstBucket) continue;

            double volPerBucket = barVol / (lastBucket - firstBucket + 1);
            for (int b = firstBucket; b <= lastBucket; b++) {
                buckets.merge(b, volPerBucket, Double::sum);
            }
        }

        // 组装 Level 列表
        double currentPrice = bars.get(n - 1).close().doubleValue();
        double totalVol = buckets.values().stream().mapToDouble(Double::doubleValue).sum();
        double avgVol = totalVol / bucketCount;
        double hvnThreshold = avgVol * 1.2;   // HVN: >120% 均量
        double lvnThreshold = avgVol * 0.5;   // LVN: <50% 均量

        List<Level> levels = new ArrayList<>(bucketCount);
        double maxVol = 0;
        int pocBucket = 0;
        for (var e : buckets.entrySet()) {
            int idx = e.getKey();
            double vol = e.getValue();
            double pBottom = lo + idx * step;
            double pTop = pBottom + step;
            levels.add(new Level(pBottom, pTop, vol,
                vol > hvnThreshold, vol < lvnThreshold));
            if (vol > maxVol) { maxVol = vol; pocBucket = idx; }
        }

        double poc = lo + (pocBucket + 0.5) * step;

        // 价值区间: 从POC向两侧展开直到累计68%成交量
        double vah = findValueAreaBound(buckets, bucketCount, totalVol,
            pocBucket, true, lo, step);
        double val = findValueAreaBound(buckets, bucketCount, totalVol,
            pocBucket, false, lo, step);

        return new VolumeProfile(poc, vah, val, currentPrice,
            List.copyOf(levels), avgVol, true);
    }

    /** 使用默认桶数。 */
    public VolumeProfile build(List<? extends KLineBar> bars) {
        return build(bars, DEFAULT_BUCKETS);
    }

    // ── 内部 ──

    private static VolumeProfile emptyProfile() {
        return new VolumeProfile(0, 0, 0, 0, List.of(), 0, false);
    }

    /** 从POC向一侧展开寻找价值区间边界。 */
    private static double findValueAreaBound(
            TreeMap<Integer, Double> buckets, int bucketCount,
            double totalVol, int pocBucket, boolean upward,
            double lo, double step) {

        double cumVol = buckets.getOrDefault(pocBucket, 0.0);
        double target = totalVol * VALUE_AREA_PCT;

        if (upward) {
            for (int i = pocBucket + 1; i < bucketCount; i++) {
                cumVol += buckets.getOrDefault(i, 0.0);
                if (cumVol >= target) return lo + (i + 0.5) * step;
            }
            return lo + bucketCount * step; // 扩展到顶
        } else {
            for (int i = pocBucket - 1; i >= 0; i--) {
                cumVol += buckets.getOrDefault(i, 0.0);
                if (cumVol >= target) return lo + (i + 0.5) * step;
            }
            return lo; // 扩展到底
        }
    }
}
