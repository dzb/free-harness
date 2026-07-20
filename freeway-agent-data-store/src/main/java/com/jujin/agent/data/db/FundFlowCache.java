package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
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
 * 资金流缓存 — 优先从 SQLite(FinDataStore)读取，回退到 JSONL。
 * content 字段存储 "主力流入 1.2亿" 等原始文本(SQLite TEXT 安全)。
 */
public final class FundFlowCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowCache.class);

    private final Path dir;
    private FinDataStore db;
    private final Map<String, List<String>> lineCache = new ConcurrentHashMap<>();

    @Inject
    public FundFlowCache(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/fundflow");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    public void setDbStore(FinDataStore db) { this.db = db; }

    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;
        String line = "{\"date\":\"" + date + "\",\"content\":\""
            + DataUtils.escapeJson(content) + "\"}\n";
        appendAsync(file(code), line);
        if (db != null) db.upsertFundFlow(code, date.toString(), content);
    }

    public void preloadAll() {
        if (db != null) {
            try (var cc = java.sql.DriverManager.getConnection(
                    "jdbc:sqlite:" + dir.resolveSibling("freeway.db"))) {
                var ps = cc.prepareStatement("SELECT code,date,content FROM fund_flow ORDER BY code,date");
                var rs = ps.executeQuery();
                var map = new LinkedHashMap<String, List<String>>();
                while (rs.next()) {
                    var code = rs.getString("code");
                    var line = "{\"date\":\"" + rs.getString("date") + "\",\"content\":\""
                        + DataUtils.escapeJson(rs.getString("content")) + "\"}";
                    map.computeIfAbsent(code, k -> new ArrayList<>()).add(line);
                }
                if (!map.isEmpty()) {
                    map.forEach((k, v) -> lineCache.put(k, List.copyOf(v)));
                    LOG.info("FundFlow preloaded from SQLite: {} stocks", map.size());
                } else {
                    LOG.info("FundFlow SQLite empty, will use JSONL fallback");
                }
            } catch (Exception e) {
                LOG.warn("FundFlow preload from SQLite failed: {}", e.toString());
            }
        }
    }

    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code); if (!Files.exists(f)) return Optional.empty();
        try { for (String line : Files.readAllLines(f)) {
            line = line.strip(); if (line.isBlank()) continue;
            JsonObject obj = JsonUtils.parseObject(line);
            String ds = obj.getString("date"); if (ds != null) return Optional.of(LocalDate.parse(ds));
        }} catch (Exception ignored) {}
        return Optional.empty();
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
                        results.add(obj.getString("content"));
                } catch (Exception ignored) {}
            }
            return results;
        }
        // 懒加载 SQLite
        if (db != null) {
            return db.queryFundFlow(code, asOf);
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
                        results.add(obj.getString("content"));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("FundFlowCache query failed for {}: {}", code, e.getMessage());
        }
        return results;
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
}
