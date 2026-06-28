package com.jujin.agent.data.db;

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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Date-keyed fundamentals cache for point-in-time backtest replay.
 * Captures FinIndicator records as they're fetched, keyed by report date.
 */
public final class FundamentalsCache {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsCache.class);

    private final Path dir;

    public FundamentalsCache(Path baseDir) {
        this.dir = baseDir.resolve("market/fundamentals");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    public void append(String code, List<FinIndicator> indicators) {
        if (indicators.isEmpty()) return;
        try {
            var sb = new StringBuilder();
            for (var ind : indicators) {
                if (ind.reportDate() == null) continue;
                sb.append("{\"reportDate\":\"").append(ind.reportDate())
                  .append("\",\"revenue\":").append(ind.revenue() != null ? ind.revenue() : 0)
                  .append(",\"netProfit\":").append(ind.netProfit() != null ? ind.netProfit() : 0)
                  .append(",\"roe\":").append(ind.roe() != null ? ind.roe() : 0)
                  .append(",\"eps\":").append(ind.eps() != null ? ind.eps() : 0)
                  .append("}\n");
            }
            Files.writeString(file(code), sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("FundamentalsCache append failed: {}", e.getMessage());
        }
    }

    /** Get the most recent fundamentals as of a date. */
    public String query(String code, LocalDate asOf) {
        Path f = file(code);
        if (!Files.exists(f)) return "";
        String best = "";
        LocalDate bestDate = null;
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("reportDate");
                    if (ds == null) continue;
                    LocalDate d = LocalDate.parse(ds);
                    if (!d.isAfter(asOf) && (bestDate == null || d.isAfter(bestDate))) {
                        bestDate = d;
                        best = "营收:" + obj.getBigDecimal("revenue") + "亿 净利:" + obj.getBigDecimal("netProfit")
                            + "亿 ROE:" + obj.getBigDecimal("roe") + "% EPS:" + obj.getBigDecimal("eps");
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
