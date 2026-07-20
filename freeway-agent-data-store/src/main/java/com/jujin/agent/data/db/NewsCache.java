package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.NewsClient;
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
 * 新闻缓存 — 优先从 SQLite(DbStore)读取，回退到 JSONL。
 * body(正文)可能数KB，SQLite TEXT 无长度限制安全存储。
 */
public final class NewsCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(NewsCache.class);

    private final Path dir;
    private FinDataStore db; // nullable, set via setDbStore
    private final Map<String, List<String>> lineCache = new ConcurrentHashMap<>();

    @Inject
    public NewsCache(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/news");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    public void setDbStore(FinDataStore db) { this.db = db; }

    public void append(String code, List<NewsClient.NewsArticle> articles, LocalDate fetchDate) {
        if (articles.isEmpty()) return;
        var sb = new StringBuilder();
        for (var a : articles) {
            if (a.date() == null) continue;
            sb.append("{\"date\":\"").append(escape(a.date().toString()))
              .append("\",\"title\":\"").append(escape(a.title()))
              .append("\",\"text\":\"").append(escape(a.summary()))
              .append("\"}\n");
        }
        if (!sb.isEmpty()) {
            appendAsync(file(code), sb.toString());
            if (db != null) {
                for (var a : articles) {
                    if (a.date() == null) continue;
                    db.upsertNews(code, a.date().toString(), a.title(), a.summary(), null);
                }
            }
        }
    }

    /** 预加载到内存。 */
    public void preloadAll() {
        if (db != null) {
            try (var cc = java.sql.DriverManager.getConnection(
                    "jdbc:sqlite:" + dir.resolveSibling("freeway.db"))) {
                var ps = cc.prepareStatement("SELECT code,title,body,date FROM news ORDER BY code,date");
                var rs = ps.executeQuery();
                var map = new LinkedHashMap<String, List<String>>();
                while (rs.next()) {
                    var code = rs.getString("code");
                    var line = "{\"date\":\"" + rs.getString("date") + "\",\"title\":\""
                        + DataUtils.escapeJson(rs.getString("title"))
                        + "\",\"text\":\"" + DataUtils.escapeJson(rs.getString("body") != null ? rs.getString("body") : "")
                        + "\"}";
                    map.computeIfAbsent(code, k -> new ArrayList<>()).add(line);
                }
                if (!map.isEmpty()) {
                    map.forEach((k, v) -> lineCache.put(k, List.copyOf(v)));
                    LOG.info("News preloaded from SQLite: {} stocks", map.size());
                } else {
                    LOG.info("News SQLite empty, will use JSONL fallback");
                }
            } catch (Exception e) {
                LOG.warn("News preload from SQLite failed: {}", e.toString());
            }
        }
    }

    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        List<String> cached = lineCache.get(code);
        if (cached != null) {
            for (String line : cached) {
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                        results.add(obj.getString("title") + " — " + obj.getString("text"));
                } catch (Exception ignored) {}
            }
            return results;
        }
        // 懒加载
        if (db != null) {
            try (var c = java.sql.DriverManager.getConnection(
                    "jdbc:sqlite:" + dir.resolveSibling("freeway.db"))) {
                var ps = c.prepareStatement("SELECT date,title,body FROM news WHERE code=? AND date<=? ORDER BY date DESC");
                ps.setString(1, code); ps.setString(2, asOf.toString());
                var rs = ps.executeQuery();
                while (rs.next()) {
                    var t = rs.getString("title"); var b = rs.getString("body");
                    results.add((t != null ? t : "") + " — " + (b != null ? b : ""));
                }
                return results;
            } catch (Exception e) { /* fallback to JSONL */ }
        }
        // JSONL 回退
        Path f = file(code);
        if (!Files.exists(f)) return results;
        try (var lines = Files.lines(f)) {
            for (String line : lines.toList()) {
                line = line.strip(); if (line.isBlank()) continue;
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

    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code); if (!Files.exists(f)) return Optional.empty();
        try { for (String line : Files.readAllLines(f)) {
            line = line.strip(); if (line.isBlank()) continue;
            JsonObject obj = JsonUtils.parseObject(line);
            String ds = obj.getString("date");
            if (ds != null) return Optional.of(LocalDate.parse(ds));
        }} catch (Exception ignored) {}
        return Optional.empty();
    }

    public Optional<LocalDate> latestDate(String code) {
        Path f = file(code); if (!Files.exists(f)) return Optional.empty();
        try (var lines = Files.lines(f)) {
            String last = null;
            for (String line : lines.toList()) { if (!line.isBlank()) last = line; }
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
