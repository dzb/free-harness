package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.FundamentalsClient.FinIndicator;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基本面缓存 — 优先从 SQLite(通过 DbStore)读取，回退到 JSONL。
 *
 * <p>API 兼容 {@link #queryHistory(String, LocalDate, int, int)} 返回 JSON 字符串，
 * 调用方无需改动。写入始终写 JSONL（向后兼容），同时写入 SQLite。
 */
public final class FundamentalsCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsCache.class);

    private final Path dir;
    private FinDataStore db; // nullable, set via setDbStore

    // 内存缓存: code → JSON 行列表（preloadAll 或懒加载）
    private final Map<String, List<String>> lineCache = new ConcurrentHashMap<>();

    @Inject
    public FundamentalsCache(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/fundamentals");
        this.db = null;
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 注入 DbStore 引用（可选 — 不设置则用 JSONL 回退）。 */
    public void setDbStore(FinDataStore db) {
        this.db = db;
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
        if (!sb.isEmpty()) {
            appendAsync(file(code), sb.toString());
            // 写入 SQLite
            if (db != null) {
                try {
                    List<FinDataStore.FundRow> rows = new ArrayList<>();
                    for (var ind : indicators) {
                        rows.add(toFundRow(code, ind));
                    }
                    db.upsertFundamentals(rows);
                } catch (Exception e) {
                    LOG.warn("DbStore append failed for {}: {}", code, e.getMessage());
                }
            }
        }
    }

    /** 预热缓存 — 从 SQLite 或 JSONL 全量加载到内存。 */
    public void preloadAll() {
        if (db != null) {
            // 从 SQLite 加载
            var allCodes = listStockCodes();
            int count = 0;
            for (String code : allCodes) {
                var rows = db.queryFundamentals(code, 40);
                if (!rows.isEmpty()) {
                    lineCache.put(code, toJsonLines(rows));
                    count++;
                }
            }
            LOG.info("Fundamentals preloaded from SQLite: {} stocks", count);
        } else {
            // 回退到 JSONL
            try (var files = Files.list(dir)) {
                files.filter(f -> f.toString().endsWith(".jsonl")).forEach(f -> {
                    var code = f.getFileName().toString().replace(".jsonl", "");
                    try { lineCache.put(code, Files.readAllLines(f)); }
                    catch (Exception e) { /* skip */ }
                });
            } catch (Exception e) {
                LOG.warn("preloadAll JSONL failed: {}", e.getMessage());
            }
            LOG.info("Fundamentals preloaded from JSONL: {} stocks", lineCache.size());
        }
    }

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays, int maxQuarters) {
        var results = new ArrayList<String>();
        List<String> allLines = lineCache.get(code);
        if (allLines == null) {
            // 懒加载
            if (db != null) {
                var rows = db.queryFundamentals(code, 40);
                if (!rows.isEmpty()) {
                    allLines = toJsonLines(rows);
                    lineCache.put(code, allLines);
                }
            }
            if (allLines == null) {
                Path f = file(code);
                if (!Files.exists(f)) return results;
                try { allLines = Files.readAllLines(f); lineCache.put(code, allLines); }
                catch (IOException e) { return results; }
            }
        }
        var entries = new ArrayList<String[]>();
        for (String line : allLines) {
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
        entries.sort((a, b) -> b[0].compareTo(a[0]));
        for (int i = 0; i < Math.min(maxQuarters, entries.size()); i++) {
            results.add(entries.get(i)[1]);
        }
        return results;
    }

    /** 最新一期基本面文本摘要（API 兼容）。 */
    public String query(String code, LocalDate asOf) { return query(code, asOf, 90); }

    public String query(String code, LocalDate asOf, int publishLagDays) {
        if (db != null) {
            var opt = db.queryFundamentalAsOf(code, asOf);
            if (opt.isPresent()) {
                var r = opt.get();
                return "营收:" + r.revenue() + "亿 净利:" + r.netProfit()
                    + "亿 ROE:" + r.roe() + "% EPS:" + r.eps();
            }
        }
        // JSONL 回退
        Path f = file(code);
        if (!Files.exists(f)) return "";
        String best = ""; LocalDate bestDate = null;
        try (var lines = Files.lines(f)) {
            for (String line : lines.toList()) {
                line = line.strip(); if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("reportDate");
                    if (ds == null) continue;
                    LocalDate rd = LocalDate.parse(ds.substring(0, 10));
                    if (!rd.isAfter(asOf) && !rd.plusDays(publishLagDays).isAfter(asOf)) {
                        if (bestDate == null || rd.isAfter(bestDate)) {
                            bestDate = rd;
                            best = "营收:" + obj.getBigDecimal("revenue") + "亿 净利:" + obj.getBigDecimal("netProfit")
                                + "亿 ROE:" + obj.getBigDecimal("roe") + "% EPS:" + obj.getBigDecimal("eps");
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (IOException e) { LOG.warn("FundamentalsCache query failed: {}", e.getMessage()); }
        return best;
    }

    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip(); if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("reportDate");
                if (ds != null) return Optional.of(LocalDate.parse(ds.substring(0, 10)));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }

    private static FinDataStore.FundRow toFundRow(String code, FinIndicator ind) {
        return new FinDataStore.FundRow(code, "CN",
            ind.reportDate() != null ? ind.reportDate().substring(0, 10) : "",
            ind.revenue(), ind.netProfit(), ind.roe(), ind.eps(), ind.bps(),
            ind.grossMargin(), ind.netMargin(), ind.debtRatio(), ind.currentRatio(),
            ind.revenueYoy(), ind.netProfitYoy(), ind.opCashFlowPerShare(),
            ind.totalAssets(), ind.totalEquity());
    }

    private static List<String> toJsonLines(List<FinDataStore.FundRow> rows) {
        var result = new ArrayList<String>(rows.size());
        for (var r : rows) {
            result.add("{\"reportDate\":\"" + r.reportDate() + "\""
                + ",\"revenue\":\"" + nvl(r.revenue()) + "\""
                + ",\"netProfit\":\"" + nvl(r.netProfit()) + "\""
                + ",\"roe\":\"" + nvl(r.roe()) + "\""
                + ",\"eps\":\"" + nvl(r.eps()) + "\""
                + ",\"bps\":\"" + nvl(r.bps()) + "\""
                + ",\"grossMargin\":\"" + nvl(r.grossMargin()) + "\""
                + ",\"netMargin\":\"" + nvl(r.netMargin()) + "\""
                + ",\"debtRatio\":\"" + nvl(r.debtRatio()) + "\""
                + ",\"currentRatio\":\"" + nvl(r.currentRatio()) + "\""
                + ",\"revenueYoy\":\"" + nvl(r.revenueYoy()) + "\""
                + ",\"netProfitYoy\":\"" + nvl(r.netProfitYoy()) + "\""
                + ",\"opCashFlowPerShare\":\"" + nvl(r.opCfPerShare()) + "\""
                + ",\"totalAssets\":\"" + nvl(r.totalAssets()) + "\""
                + ",\"totalEquity\":\"" + nvl(r.totalEquity()) + "\"}");
        }
        return result;
    }

    private static String nvl(Double v) { return v != null ? v.toString() : "0"; }

    private static List<String> listStockCodes() {
        var codes = new ArrayList<String>();
        var klineDir = Path.of(System.getProperty("user.home"), ".freeway-agent", "market", "kline", "CN");
        try (var files = Files.list(klineDir)) {
            files.filter(f -> f.toString().endsWith(".bin") && !f.toString().contains("_"))
                .forEach(f -> codes.add(f.getFileName().toString().replace(".bin", "")));
        } catch (Exception ignored) {}
        return codes;
    }
}
