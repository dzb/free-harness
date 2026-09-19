package com.jujin.harness.data.db;

import com.jujin.harness.data.client.CninfoClient.Announcement;
import com.jujin.harness.data.DataUtils;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;


/**
 * Date-keyed announcement cache for 巨潮资讯 (cninfo.com.cn).
 *
 * <p>Each line captures a single announcement with its type, title,
 * and PDF URL, stamped with the fetch date for backtest replay.
 *
 * <p>Files: {@code ~/.free-harness/market/announcements/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","title":"...","type":"...","pdf":"..."}
 */
public final class AnnouncementsCache extends DateCacheBase {

    @com.jujin.freeway.ioc.annotation.Inject
    public AnnouncementsCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        super(baseDir, "market/announcements");
    }

    @Override protected String cacheId() { return "announcements"; }

    /** 追加公告记录 — 精确行去重，重复回填不产生重复行。 */
    public void append(String code, List<Announcement> announcements, LocalDate fetchDate) {
        if (announcements == null || announcements.isEmpty()) return;
        var lines = new ArrayList<String>(announcements.size());
        for (var a : announcements) {
            lines.add("{\"date\":\"" + fetchDate
              + "\",\"title\":\"" + DataUtils.escapeJson(a.title())
              + "\",\"type\":\"" + DataUtils.escapeJson(a.typeName())
              + "\",\"pdf\":\"" + DataUtils.escapeJson(a.pdfUrl() != null ? a.pdfUrl() : "") + "\"}");
        }
        dedupAppendRollingAsync(file(code), lines, 800);
    }

    /** Query announcements as-of a specific date. */
    public List<String> query(String code, LocalDate asOf) {
        return datedEntries(code, asOf, obj ->
            "[" + obj.getString("type") + "] " + obj.getString("title"))
            .stream().map(Map.Entry::getValue).toList();
    }

    /** Latest announcement date for freshness detection. */
    public Optional<LocalDate> latestDate(String code) {
        return scanDates(code, (a, b) -> b);
    }

    /** Earliest announcement date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        return scanDates(code, (a, b) -> a);
    }
}