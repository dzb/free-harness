package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Date-keyed analyst consensus cache (一致预期).
 *
 * <p>Stores EPS/PE/PEG consensus estimates from analysts, stamped with
 * fetch date for tracking how expectations change over time.
 *
 * <p>Files: {@code ~/.free-agent/market/consensus/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","fiscalYear":"2026","analystCount":12,"eps":2.5,"pe":20.0,"peg":1.2}
 */
public final class ConsensusCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(ConsensusCache.class);

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public ConsensusCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/consensus");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 追加一致预期记录 — 精确行去重，重复回填不产生重复行。 */
    public void append(String code, LocalDate fetchDate, List<ConsensusRecord> records) {
        if (records == null || records.isEmpty()) return;
        var lines = new ArrayList<String>(records.size());
        for (var r : records) {
            lines.add("{\"date\":\"" + fetchDate
              + "\",\"fiscalYear\":\"" + escape(r.fiscalYear())
              + "\",\"analystCount\":" + r.analystCount()
              + ",\"eps\":" + (r.eps() != null ? r.eps() : "null")
              + ",\"pe\":" + (r.pe() != null ? r.pe() : "null")
              + ",\"peg\":" + (r.peg() != null ? r.peg() : "null") + "}");
        }
        dedupAppendAsync(file(code), lines);
    }

    /** Query consensus history as-of a date. Returns formatted strings. */
    public List<String> query(String code, LocalDate asOf) {
        // 走串行读，与追加写互斥，避免读到半行
        var result = readSerialized(() -> {
            var results = new ArrayList<String>();
            Path f = file(code);
            if (!Files.exists(f)) return results;
            try (var lines = Files.lines(f)) {
                var it = lines.iterator();
                while (it.hasNext()) {
                    String line = it.next().strip();
                    if (line.isBlank()) continue;
                    try {
                        JsonObject obj = JsonUtils.parseObject(line);
                        if (obj == null) continue;
                        String ds = obj.getString("date");
                        if (ds != null && !LocalDate.parse(ds).isAfter(asOf)) {
                            String fy = obj.getString("fiscalYear");
                            Integer cnt = obj.getInt("analystCount");
                            var eps = obj.getBigDecimal("eps");
                            var pe = obj.getBigDecimal("pe");
                            results.add(String.format("FY%s %d家 EPS:%.2f PE:%.1f",
                                fy != null ? fy : "?", cnt != null ? cnt : 0,
                                eps != null ? eps.doubleValue() : 0,
                                pe != null ? pe.doubleValue() : 0));
                        }
                    } catch (Exception ignored) {}
                }
            } catch (IOException e) {
                LOG.warn("ConsensusCache query failed for {}: {}", code, e.getMessage());
            }
            return results;
        });
        return result != null ? result : List.of();
    }

    /**
     * Get the latest consensus as-of a date.
     * JSONL is append-only, so the last matched entry is chronologically the latest.
     */
    public String queryLatest(String code, LocalDate asOf) {
        var all = query(code, asOf);
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
    private static String escape(String s) { return DataUtils.escapeJson(s); }

    /** Consensus estimate record. */
    public record ConsensusRecord(String fiscalYear, int analystCount,
                                  Double eps, Double pe, Double peg) {}
}
