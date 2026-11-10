package com.jujin.harness.market.cache;

import com.jujin.harness.market.DataUtils;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Date-keyed analyst consensus cache (一致预期).
 *
 * <p>Stores EPS/PE/PEG consensus estimates from analysts, stamped with
 * fetch date for tracking how expectations change over time.
 *
 * <p>Files: {@code ~/.free-harness/market/consensus/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","fiscalYear":"2026","analystCount":12,"eps":2.5,"pe":20.0,"peg":1.2}
 */
public final class ConsensusCache extends DateCacheBase {

    /** 测试用：旧路径形状（baseDir/market/consensus），与既有测试断言对齐。 */
    public ConsensusCache(java.nio.file.Path baseDir) {
        super(baseDir.resolve("market"), "consensus");
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public ConsensusCache() {
        super(com.jujin.harness.market.DataLayout.cacheDir(), "consensus");
    }

    @Override protected String cacheId() { return "consensus"; }

    /** 追加一致预期记录 — 精确行去重，重复回填不产生重复行。 */
    public void append(String code, LocalDate fetchDate, List<ConsensusRecord> records) {
        if (records == null || records.isEmpty()) return;
        var lines = new ArrayList<String>(records.size());
        for (var r : records) {
            lines.add("{\"date\":\"" + fetchDate
              + "\",\"fiscalYear\":\"" + DataUtils.escapeJson(r.fiscalYear())
              + "\",\"analystCount\":" + r.analystCount()
              + ",\"eps\":" + (r.eps() != null ? r.eps() : "null")
              + ",\"pe\":" + (r.pe() != null ? r.pe() : "null")
              + ",\"peg\":" + (r.peg() != null ? r.peg() : "null") + "}");
        }
        dedupAppendRollingAsync(file(code), lines, 800);
    }

    /** Query consensus history as-of a date. Returns formatted strings. */
    public List<String> query(String code, LocalDate asOf) {
        return datedEntries(code, asOf, obj -> {
            String fy = obj.getString("fiscalYear");
            Integer cnt = obj.getInt("analystCount");
            var eps = obj.getBigDecimal("eps");
            var pe = obj.getBigDecimal("pe");
            return String.format("FY%s %d家 EPS:%.2f PE:%.1f",
                fy != null ? fy : "?", cnt != null ? cnt : 0,
                eps != null ? eps.doubleValue() : 0,
                pe != null ? pe.doubleValue() : 0);
        }).stream().map(Map.Entry::getValue).toList();
    }

    /**
     * Get the latest consensus as-of a date.
     * JSONL is append-only, so the last matched entry is chronologically the latest.
     */
    public String queryLatest(String code, LocalDate asOf) {
        var all = query(code, asOf);
        return all.isEmpty() ? "" : all.get(all.size() - 1);
    }

    /** Earliest consensus date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        return scanDates(code, (a, b) -> a);
    }

    /** Latest consensus date for freshness detection. Empty if no cache file. */
    public Optional<LocalDate> latestDate(String code) {
        return scanDates(code, (a, b) -> b);
    }

    /** Consensus estimate record. */
    public record ConsensusRecord(String fiscalYear, int analystCount,
                                  Double eps, Double pe, Double peg) {}
}