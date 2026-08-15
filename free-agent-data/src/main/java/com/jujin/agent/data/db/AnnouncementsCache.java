package com.jujin.agent.data.db;

import com.jujin.agent.data.client.CninfoClient.Announcement;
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
import java.util.Optional;
import com.jujin.agent.data.client.CninfoClient;

/**
 * Date-keyed announcement cache for 巨潮资讯 (cninfo.com.cn).
 *
 * <p>Each line captures a single announcement with its type, title,
 * and PDF URL, stamped with the fetch date for backtest replay.
 *
 * <p>Files: {@code ~/.free-agent/market/announcements/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","title":"...","type":"...","pdf":"..."}
 */
public final class AnnouncementsCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(AnnouncementsCache.class);

    private final Path dir;

    @com.jujin.freeway.ioc.annotation.Inject
    public AnnouncementsCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/announcements");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** 追加公告记录 — 精确行去重，重复回填不产生重复行。 */
    public void append(String code, List<Announcement> announcements, LocalDate fetchDate) {
        if (announcements == null || announcements.isEmpty()) return;
        var lines = new ArrayList<String>(announcements.size());
        for (var a : announcements) {
            lines.add("{\"date\":\"" + fetchDate
              + "\",\"title\":\"" + escape(a.title())
              + "\",\"type\":\"" + escape(a.typeName())
              + "\",\"pdf\":\"" + escape(a.pdfUrl() != null ? a.pdfUrl() : "") + "\"}");
        }
        dedupAppendAsync(file(code), lines);
    }

    /** Query announcements as-of a specific date. */
    public List<String> query(String code, LocalDate asOf) {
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
                            results.add("[" + obj.getString("type") + "] " + obj.getString("title"));
                        }
                    } catch (Exception ignored) {}
                }
            } catch (IOException e) {
                LOG.warn("AnnouncementsCache query failed for {}: {}", code, e.getMessage());
            }
            return results;
        });
        return result != null ? result : List.of();
    }

    /** Latest announcement date for freshness detection. */
    public Optional<LocalDate> latestDate(String code) {
        var result = readSerialized(() -> {
            Path f = file(code);
            if (!Files.exists(f)) return Optional.<LocalDate>empty();
            try (var lines = Files.lines(f)) {
                String last = null;
                var it = lines.iterator();
                while (it.hasNext()) {
                    String line = it.next().strip();
                    if (!line.isBlank()) last = line;
                }
                if (last != null) {
                    JsonObject obj = JsonUtils.parseObject(last);
                    String ds = obj.getString("date");
                    if (ds != null) return Optional.of(LocalDate.parse(ds));
                }
            } catch (Exception ignored) {}
            return Optional.<LocalDate>empty();
        });
        return result != null ? result : Optional.empty();
    }

    /** Earliest announcement date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        var result = readSerialized(() -> {
            Path f = file(code);
            if (!Files.exists(f)) return Optional.<LocalDate>empty();
            try {
                for (String line : Files.readAllLines(f)) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null) return Optional.of(LocalDate.parse(ds));
                }
            } catch (Exception ignored) {}
            return Optional.<LocalDate>empty();
        });
        return result != null ? result : Optional.empty();
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
