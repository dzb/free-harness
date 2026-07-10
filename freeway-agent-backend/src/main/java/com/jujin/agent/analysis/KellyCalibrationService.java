package com.jujin.agent.analysis;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 凯利公式校准服务 — 统计每个技术评分段的真实胜率和盈亏比。
 *
 * <p>遍历所有历史K线数据，对每个可能的入场点计算技术评分和未来收益，
 * 汇总出 score→winRate→kelly 的映射表。
 */
public final class KellyCalibrationService {

    private static final Logger LOG = LoggerFactory.getLogger(KellyCalibrationService.class);

    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final Path appDir;

    /** 技术评分分桶宽度。 */
    private static final int BUCKET_SIZE = 10;

    /** 需要多少根K线才能计算评分。 */
    private static final int MIN_BARS = 250;

    /** 持仓周期（交易日）。 */
    private static final int[] HOLDING_PERIODS = {5, 10, 20, 60};

    @Inject
    public KellyCalibrationService(@Inject("appDir") Path appDir,
                                    StockInfoIndex stockInfoIndex,
                                    KlineStore klineStore) {
        this.appDir = appDir;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 运行全量校准。遍历全部有K线数据的CN股票，统计各分数段表现。
     *
     * @param sampleRatio 采样比例 (0.01~1.0)。全量太慢时用。
     */
    public KellyTable calibrate(double sampleRatio) {
        stockInfoIndex.ensureLoaded();
        var codes = stockInfoIndex.allCnCodes();
        // 采样
        if (sampleRatio < 1.0) {
            var shuffled = new ArrayList<>(codes);
            Collections.shuffle(shuffled);
            codes = shuffled.subList(0, Math.max(1, (int)(codes.size() * sampleRatio)));
        }

        LOG.info("Kelly calibration starting: {} stocks", codes.size());
        long start = System.currentTimeMillis();

        // 每个持仓周期独立统计
        var tables = new LinkedHashMap<Integer, BucketStats>();

        for (int hp : HOLDING_PERIODS) {
            tables.put(hp, new BucketStats());
        }

        int processed = 0;
        for (String code : codes) {
            try {
                var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                    LocalDate.now().minusDays(2000), LocalDate.now());
                if (bars == null || bars.size() < MIN_BARS + 60) continue;

                processed++;
                // 滑动窗口：对每个可能的入场点计算
                for (int entry = MIN_BARS; entry < bars.size() - 60; entry += 5) { // 每5天采样一个入场点
                    var window = bars.subList(entry - MIN_BARS, entry);
                    double techScore = computeTechScore(window);
                    if (techScore < 0) continue;

                    int bucket = ((int)techScore / BUCKET_SIZE) * BUCKET_SIZE;

                    for (int hp : HOLDING_PERIODS) {
                        int exit = entry + hp;
                        if (exit >= bars.size()) continue;
                        double entryPrice = bars.get(entry).close().doubleValue();
                        double exitPrice = bars.get(exit).close().doubleValue();
                        double ret = (exitPrice - entryPrice) / entryPrice * 100;
                        tables.get(hp).record(bucket, ret);
                    }
                }

                if (processed % 100 == 0) {
                    LOG.info("  processed {} stocks...", processed);
                }
            } catch (Exception e) {
                LOG.debug("Skipped {}: {}", code, e.getMessage());
            }
        }

        long elapsed = System.currentTimeMillis() - start;
        LOG.info("Kelly calibration done: {} stocks in {}s. {} buckets per holding period.",
            processed, elapsed / 1000, tables.get(20).buckets().size());

        var result = new KellyTable(processed, tables);
        persist(result);
        return result;
    }

    /** 读取已有的校准表。 */
    public KellyTable load() {
        var f = calibrationFile();
        if (!Files.exists(f)) return null;
        try {
            var json = Files.readString(f);
            return parseTable(json);
        } catch (Exception e) {
            LOG.warn("Failed to load calibration: {}", e.getMessage());
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private double computeTechScore(List<? extends KLineBar> bars) {
        var ts = TechnicalSummary.compute(bars);
        if (ts == null) return -1;

        double score = 50;
        if (ts.maAlignment() != null) {
            if (ts.maAlignment().contains("多头")) score += 30;
            else if (ts.maAlignment().contains("空头")) score -= 15;
            else score += 5;
        }
        if (ts.chg5d() != null) {
            double c = ts.chg5d().doubleValue();
            if (c > 5) score += 15; else if (c > 2) score += 8; else if (c > 0) score += 3;
            else if (c < -5) score -= 10; else if (c < -2) score -= 5;
        }
        if (ts.chg20d() != null) {
            double c = ts.chg20d().doubleValue();
            if (c > 10) score += 10; else if (c > 5) score += 5; else if (c > 0) score += 2;
            else if (c < -10) score -= 8; else if (c < -5) score -= 3;
        }
        if (ts.macdSignal() != null) {
            if (ts.macdSignal().contains("金叉")) score += 12;
            else if (ts.macdSignal().contains("多头持续")) score += 5;
            else if (ts.macdSignal().contains("死叉")) score -= 8;
            else if (ts.macdSignal().contains("空头持续")) score -= 3;
        }
        if (ts.rsi14() != null) {
            double r = ts.rsi14().doubleValue();
            if (r > 55 && r <= 70) score += 8; else if (r > 70) score += 5;
            else if (r > 45) score += 3; else if (r < 25) score += 3; else if (r < 30) score -= 2;
        }
        if (ts.volDivergence() != null) {
            if (ts.volDivergence().contains("顶背离")) score -= 10;
            else if (ts.volDivergence().contains("底背离")) score += 8;
        }
        if (ts.volRatio() != null) {
            double vr = ts.volRatio().doubleValue();
            if (vr > 2.0) score += 5; else if (vr > 1.2) score += 2; else if (vr < 0.5) score -= 3;
        }
        if (ts.bollPosition() != null) {
            if (ts.bollPosition().contains("下轨")) score += 5;
            else if (ts.bollPosition().contains("中轨上方")) score += 3;
            else if (ts.bollPosition().contains("上轨")) score -= 3;
        }
        return Math.max(0, Math.min(100, score));
    }

    private void persist(KellyTable table) {
        try {
            var f = calibrationFile();
            Files.createDirectories(f.getParent());
            Files.writeString(f, JsonUtils.stringify(table.toJson()));
            LOG.info("Calibration saved to {}", f);
        } catch (Exception e) {
            LOG.warn("Failed to persist calibration: {}", e.getMessage());
        }
    }

    private Path calibrationFile() {
        return appDir.resolve("diagnosis/calibration/kelly.json");
    }

    @SuppressWarnings("unchecked")
    private KellyTable parseTable(String json) {
        var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
        int stockCount = 0;
        var sv = obj.getInt("stockCount");
        if (sv != null) stockCount = sv;
        var tables = new LinkedHashMap<Integer, BucketStats>();
        var raws = obj.getObject("tables");
        if (raws != null) {
            for (var hpKey : raws.keySet()) {
                int hp = Integer.parseInt(hpKey);
                var hpObj = raws.getObject(hpKey);
                var buckets = new LinkedHashMap<Integer, BucketEntry>();
                var bkArr = hpObj.getArray("buckets");
                if (bkArr != null) {
                    for (int i = 0; i < bkArr.size(); i++) {
                        var b = bkArr.getObject(i);
                        if (b == null) continue;
                        int score = b.getInt("scoreBucket");
                        int count = b.getInt("samples");
                        int wins = b.getInt("wins");
                        double totalRet = b.getDouble("totalReturn");
                        double totalWinRet = b.getDouble("totalWinReturn");
                        double totalLossRet = b.getDouble("totalLossReturn");
                        buckets.put(score, new BucketEntry(score, count, wins, totalRet, totalWinRet, totalLossRet));
                    }
                }
                tables.put(hp, new BucketStats(buckets));
            }
        }
        return new KellyTable(stockCount, tables);
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 一个分数桶的统计。 */
    public record BucketEntry(
        int scoreBucket,     // 0,10,20,...,90
        int samples,         // 样本数
        int wins,            // 正收益次数
        double totalReturn,  // 总收益（%）
        double totalWinReturn,   // 正收益总和
        double totalLossReturn   // 负收益绝对值总和
    ) {
        public double winRate() { return samples > 0 ? (double) wins / samples : 0; }
        public double avgReturn() { return samples > 0 ? totalReturn / samples : 0; }
        public double avgWin() { return wins > 0 ? totalWinReturn / wins : 0; }
        public double avgLoss() { int losses = samples - wins; return losses > 0 ? totalLossReturn / losses : 0; }
        /** 盈亏比 b = avgWin / avgLoss */
        public double b() { double al = avgLoss(); return al > 0 ? avgWin() / al : 1.0; }
        /** 凯利仓位 f = (b * p - q) / b */
        public double kelly() {
            double p = winRate(), q = 1 - p, b = b();
            double f = (b * p - q) / b;
            return f > 0 ? Math.min(f, 0.4) : 0; // 上限40%避免激进
        }
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("scoreBucket", scoreBucket);
            m.put("samples", samples);
            m.put("wins", wins);
            m.put("winRate", Math.round(winRate() * 1000) / 1000.0);
            m.put("avgReturn", Math.round(avgReturn() * 10) / 10.0);
            m.put("avgWin", Math.round(avgWin() * 10) / 10.0);
            m.put("avgLoss", Math.round(avgLoss() * 10) / 10.0);
            m.put("b", Math.round(b() * 10) / 10.0);
            m.put("kelly", Math.round(kelly() * 100) / 100.0);
            return m;
        }
    }

    /** 一个持仓周期下的全部分数桶。 */
    public record BucketStats(Map<Integer, BucketEntry> buckets) {
        BucketStats() { this(new LinkedHashMap<>()); }
        synchronized void record(int scoreBucket, double returnPct) {
            var b = buckets.getOrDefault(scoreBucket,
                new BucketEntry(scoreBucket, 0, 0, 0, 0, 0));
            buckets.put(scoreBucket, new BucketEntry(
                scoreBucket, b.samples + 1,
                returnPct > 0 ? b.wins + 1 : b.wins,
                b.totalReturn + returnPct,
                returnPct > 0 ? b.totalWinReturn + returnPct : b.totalWinReturn,
                returnPct <= 0 ? b.totalLossReturn + Math.abs(returnPct) : b.totalLossReturn));
        }
    }

    /** 完整校准结果。 */
    public record KellyTable(int stockCount, Map<Integer, BucketStats> tables) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("stockCount", stockCount);
            m.put("tables", tables.entrySet().stream().collect(Collectors.toMap(
                e -> e.getKey().toString(),
                e -> {
                    var tm = new LinkedHashMap<String, Object>();
                    tm.put("holdingPeriod", e.getKey());
                    tm.put("buckets", e.getValue().buckets().values().stream()
                        .map(BucketEntry::toJson).toList());
                    return tm;
                })));
            return m;
        }
    }
}
