package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.FundamentalsClient.FinIndicator;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Date-keyed fundamentals cache for point-in-time backtest replay.
 * Captures FinIndicator records as they're fetched, keyed by report date.
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class FundamentalsCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsCache.class);

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundamentalsCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/fundamentals");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    public void append(String code, List<FinIndicator> indicators) {
        if (indicators.isEmpty()) return;

        var sb = new StringBuilder();
        for (var ind : indicators) {
            if (ind.reportDate() == null) continue;
            sb.append("{\"reportDate\":\"").append(ind.reportDate())
                    .append("\",\"revenue\":").append(DataUtils.escapeJson(ind.revenue() != null ? ind.revenue().toString() : "0"))
              .append(",\"netProfit\":").append(ind.netProfit() != null ? ind.netProfit() : 0)
              .append(",\"roe\":").append(ind.roe() != null ? ind.roe() : 0)
              .append(",\"eps\":").append(ind.eps() != null ? ind.eps() : 0)
              .append(",\"bps\":").append(ind.bps() != null ? ind.bps() : 0)
              .append(",\"grossMargin\":").append(ind.grossMargin() != null ? ind.grossMargin() : 0)
              .append(",\"netMargin\":").append(ind.netMargin() != null ? ind.netMargin() : 0)
              .append(",\"debtRatio\":").append(ind.debtRatio() != null ? ind.debtRatio() : 0)
              .append(",\"currentRatio\":").append(ind.currentRatio() != null ? ind.currentRatio() : 0)
              .append(",\"revenueYoy\":").append(ind.revenueYoy() != null ? ind.revenueYoy() : 0)
              .append(",\"netProfitYoy\":").append(ind.netProfitYoy() != null ? ind.netProfitYoy() : 0)
              .append(",\"opCashFlowPerShare\":").append(ind.opCashFlowPerShare() != null ? ind.opCashFlowPerShare() : 0)
              .append(",\"totalAssets\":").append(ind.totalAssets() != null ? DataUtils.escapeJson(ind.totalAssets().toString()) : "0")
              .append(",\"totalEquity\":").append(ind.totalEquity() != null ? DataUtils.escapeJson(ind.totalEquity().toString()) : "0")
              .append("}\n");
        }
        appendAsync(file(code), sb.toString());
    }

    // 内存缓存: code → 原始行列表（启动后只读，不回填）
    private final java.util.Map<String, List<String>> lineCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 预热缓存 — 读取所有文件到内存。可在后台线程调用。 */
    public void preloadAll() {
        try (var files = java.nio.file.Files.list(dir)) {
            files.filter(f -> f.toString().endsWith(".jsonl")).forEach(f -> {
                var code = f.getFileName().toString().replace(".jsonl", "");
                try { lineCache.put(code, java.nio.file.Files.readAllLines(f)); }
                catch (Exception e) { /* skip */ }
            });
        } catch (Exception e) {
            LOG.warn("preloadAll failed: {}", e.getMessage());
        }
        LOG.info("Preloaded {} fundamentals files", lineCache.size());
    }

    /**
     * 获取指定日期之前最近 N 条季报数据（最新的在前）。
     * 用于计算营收增长率、盈利增长率等 YoY 指标。
     */
    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        var results = new ArrayList<String>();
        // 优先从内存缓存读取
        List<String> allLines = lineCache.get(code);
        if (allLines == null) {
            Path f = file(code);
            if (!Files.exists(f)) return results;
            try { allLines = Files.readAllLines(f); lineCache.put(code, allLines); }
            catch (IOException e) { return results; }
        }
        var entries = new ArrayList<String[]>();
            var it = allLines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("reportDate");
                    if (ds == null) continue;
                    LocalDate reportDate = LocalDate.parse(ds.substring(0, 10));
                    if (!reportDate.isAfter(asOf) && !reportDate.plusDays(publishLagDays).isAfter(asOf)) {
                        entries.add(new String[]{reportDate.toString(), line});
                    }
                } catch (Exception ignored) {}
            }
            // 按 reportDate 降序
            entries.sort((a, b) -> b[0].compareTo(a[0]));
            for (int i = 0; i < Math.min(maxQuarters, entries.size()); i++) {
                results.add(entries.get(i)[1]);
            }
        return results;
    }

    /** Earliest report date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("reportDate");
                if (ds != null) return Optional.of(LocalDate.parse(ds.substring(0, 10)));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    /** Get the most recent fundamentals as of a date (default 90-day publication lag). */
    public String query(String code, LocalDate asOf) {
        return query(code, asOf, 90);
    }

    /**
     * Get the most recent fundamentals as of a date, with publication lag.
     *
     * @param code         stock code
     * @param asOf         query date (the "today" of the backtest)
     * @param publishLagDays 报告从统计日到公告日的延迟天数。
     *                       Q1(3/31→4/30)=30, Q2(6/30→8/31)=60,
     *                       Q3(9/30→10/31)=30, 年报(12/31→4/30)=120。
     *                       保守默认 90 天。
     */
    public String query(String code, LocalDate asOf, int publishLagDays) {
        Path f = file(code);
        if (!Files.exists(f)) return "";
        String best = "";
        LocalDate bestDate = null;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("reportDate");
                    if (ds == null) continue;
                    LocalDate reportDate = LocalDate.parse(ds.substring(0, 10));
                    // 报告必须在 asOf 之前且已公开（reportDate + lag ≤ asOf）
                    if (!reportDate.isAfter(asOf) && !reportDate.plusDays(publishLagDays).isAfter(asOf)) {
                        if (bestDate == null || reportDate.isAfter(bestDate)) {
                            bestDate = reportDate;
                            best = "营收:" + obj.getBigDecimal("revenue") + "亿 净利:" + obj.getBigDecimal("netProfit")
                                + "亿 ROE:" + obj.getBigDecimal("roe") + "% EPS:" + obj.getBigDecimal("eps");
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("FundamentalsCache query failed: {}", e.getMessage());
        }
        return best;
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
}
