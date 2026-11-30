package com.jujin.harness.market.cache;
import com.jujin.harness.market.client.CninfoClient.Announcement;

import com.jujin.harness.market.DataUtils;
import com.jujin.freeway.commons.json.JsonUtils;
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

    /** 测试用：旧路径形状（baseDir/market/announcements），与既有测试断言对齐。 */
    public AnnouncementsCache(java.nio.file.Path baseDir) {
        super(baseDir.resolve("market"), "announcements");
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public AnnouncementsCache() {
        super(com.jujin.harness.kernel.DataLayout.cacheDir(), "announcements");
    }

    @Override protected String cacheId() { return "announcements"; }

    /** 追加公告记录 — 精确行去重，重复回填不产生重复行。 */
    public void append(String code, List<Announcement> announcements, LocalDate fetchDate) {
        if (announcements == null || announcements.isEmpty()) return;
        var lines = new ArrayList<String>(announcements.size());
        for (var a : announcements) {
            lines.add("{\"date\":\"" + fetchDate
              + "\",\"publishDate\":\"" + (a.date() != null ? a.date() : "")
              + "\",\"title\":\"" + DataUtils.escapeJson(a.title())
              + "\",\"type\":\"" + DataUtils.escapeJson(a.typeName())
              + "\",\"pdf\":\"" + DataUtils.escapeJson(a.pdfUrl() != null ? a.pdfUrl() : "") + "\"}");
        }
        dedupAppendRollingAsync(file(code), lines, 800);
    }

    /** 结构化公告记录 — 保留发布日期与 PDF 链接（列表文本查询会丢掉这两项）。 */
    public record Record(LocalDate publishDate, String title, String type, String pdf) {}

    /**
     * 结构化记录（新→旧，as-of 过滤）。旧缓存行没有 publishDate，回退抓取日期。
     * 供"投资者关系纪要/调研记录"等需要日期与原文链接的查询使用。
     */
    public List<Record> queryRecords(String code, LocalDate asOf) {
        var result = readSerialized(() -> {
            var out = new ArrayList<Record>();
            Path f = effectiveFile(code);
            var lines = dataLines(f);
            if (lines == null) return out;
            for (String line : lines) {
                try {
                    var obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("publishDate");
                    if (ds == null || ds.isBlank()) ds = obj.getString("date");
                    if (ds == null || ds.isBlank()) continue;
                    LocalDate d = LocalDate.parse(ds);
                    if (d.isAfter(asOf)) continue;
                    out.add(new Record(d, obj.getString("title") != null ? obj.getString("title") : "",
                        obj.getString("type") != null ? obj.getString("type") : "",
                        obj.getString("pdf") != null ? obj.getString("pdf") : ""));
                } catch (Exception ignored) { }
            }
            java.util.Collections.reverse(out);
            // 旧行（抓取日期）与升级后新行（发布日期）可能指同一条公告：
            // 按标题+PDF 去重，保留最新写入的一条。
            var seen = new java.util.HashSet<String>();
            out.removeIf(r -> !seen.add(r.title() + "|" + r.pdf()));
            return out;
        });
        return result != null ? result : List.of();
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