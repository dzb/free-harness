package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.NewsClient;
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
 * Date-keyed news cache for point-in-time backtest replay.
 * Files: {@code ~/.free-agent/market/news/{code}.jsonl}
 * Each line: {"date":"2026-06-25","title":"...","text":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class NewsCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(NewsCache.class);

    private final Path dir;

    /** 每代码新闻缓存行数上限 — 约 2 周滚动窗口（单次抓取 50 条 × 数次诊断）。 */
    private static final int MAX_NEWS_LINES = 200;

    @com.jujin.freeway.ioc.annotation.Inject
    public NewsCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/news");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append articles for a stock. 滚动保留最新 {@value #MAX_NEWS_LINES} 行（快照语义上限）。 */
    public void append(String code, List<NewsClient.NewsArticle> articles, LocalDate fetchDate) {
        if (articles.isEmpty()) return;

        var newLines = new ArrayList<String>();
        for (var a : articles) {
            if (a.date() == null) continue;
            newLines.add("{\"date\":\"" + escape(a.date().toString())
                + "\",\"title\":\"" + escape(a.title())
                + "\",\"text\":\"" + escape(a.summary())
                + "\"}");
        }
        if (!newLines.isEmpty()) {
            appendRollingAsync(file(code), newLines, MAX_NEWS_LINES);
        }
    }

    /** Query news as-of a specific date (articles published on or before date). */
    public List<String> query(String code, LocalDate asOf) {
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
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                        results.add(obj.getString("title") + " — " + obj.getString("text"));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("NewsCache query failed for {}: {}", code, e.getMessage());
        }
        return results;
    }

    /** Earliest article date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) return Optional.of(LocalDate.parse(ds));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    /** Latest article date for freshness detection. Empty if no cache file. */
    public Optional<LocalDate> latestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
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
        return Optional.empty();
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
