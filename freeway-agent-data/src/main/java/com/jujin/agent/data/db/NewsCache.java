package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Date-keyed news cache for point-in-time backtest replay.
 * Files: {@code ~/.freeway-agent/market/news/{code}.jsonl}
 * Each line: {"date":"2026-06-25","title":"...","text":"..."}
 */
public final class NewsCache {

    private static final Logger LOG = LoggerFactory.getLogger(NewsCache.class);

    private final Path dir;

    public NewsCache(Path baseDir) {
        this.dir = baseDir.resolve("market/news");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append articles for a stock. Filters to only the fetch date. */
    public void append(String code, List<NewsClient.NewsArticle> articles, LocalDate fetchDate) {
        if (articles.isEmpty()) return;
        try {
            var sb = new StringBuilder();
            for (var a : articles) {
                if (a.date() == null) continue;
                sb.append("{\"date\":\"").append(escape(a.date().toString()))
                  .append("\",\"title\":\"").append(escape(a.title()))
                  .append("\",\"text\":\"").append(escape(a.summary()))
                  .append("\"}\n");
            }
            if (!sb.isEmpty())
                Files.writeString(file(code), sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("NewsCache append failed for {}: {}", code, e.getMessage());
        }
    }

    /** Query news as-of a specific date (articles published on or before date). */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        Path f = file(code);
        if (!Files.exists(f)) return results;
        try {
            var lines = Files.readAllLines(f);
            for (String line : lines) {
                line = line.strip();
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

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
