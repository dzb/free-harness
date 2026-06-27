package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Named;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stock name index for autocomplete and search.
 *
 * <p>On first run, fetches the full A-share stock list from East Money
 * (free, no auth) and caches to disk. Subsequent starts read from cache.
 * Provides prefix/substring search by name or code.
 */
public final class StockNameIndex {

    private static final Logger LOG = LoggerFactory.getLogger(StockNameIndex.class);

    private static final String EASTMONEY_URL =
        "https://push2.eastmoney.com/api/qt/clist/get"
        + "?pn=1&pz=6000&po=1&np=1&fltt=2&invt=2"
        + "&fid=f3&fs=m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23"
        + "&fields=f12,f14";

    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final Path cacheFile;

    public StockNameIndex(@Named("appDir") Path baseDir) {
        this.cacheFile = baseDir.resolve("market").resolve("stocks.jsonl");
    }

    /** A single stock entry. */
    public record Entry(String code, String name, Market market) {}

    /** Load from cache or fetch from East Money. */
    public void ensureLoaded() {
        if (!entries.isEmpty()) return;
        if (Files.exists(cacheFile)) {
            loadFromCache();
        } else {
            fetchFromEastMoney();
        }
        if (!entries.isEmpty()) {
            // Also seed TickerResolver for backward compat
            for (var e : entries) TickerResolver.cache(e.name, e.code);
        }
        LOG.info("Stock name index loaded: {} entries", entries.size());
    }

    /**
     * Search by name or code. Returns up to {@code limit} matches
     * ordered by relevance (exact code match first, then prefix, then substring).
     */
    public List<Entry> search(String query, int limit) {
        if (query == null || query.isBlank()) return List.of();
        String q = query.trim().toLowerCase(Locale.ROOT);
        var results = new ArrayList<Entry>();

        // Phase 1: exact code match
        for (var e : entries) {
            if (e.code.equals(q) || e.code.equalsIgnoreCase(query.trim())) {
                results.add(e);
                if (results.size() >= limit) return results;
            }
        }

        // Phase 2: name prefix or code prefix
        for (var e : entries) {
            if (results.contains(e)) continue;
            if (e.code.startsWith(q) || e.name.startsWith(query.trim())) {
                results.add(e);
                if (results.size() >= limit) return results;
            }
        }

        // Phase 3: substring match in name
        for (var e : entries) {
            if (results.contains(e)) continue;
            if (e.name.contains(query.trim()) || e.name.toLowerCase(Locale.ROOT).contains(q)) {
                results.add(e);
                if (results.size() >= limit) return results;
            }
        }

        return results;
    }

    public int size() { return entries.size(); }

    // ── Internal ─────────────────────────────────────────────

    private void loadFromCache() {
        try {
            var lines = Files.readAllLines(cacheFile);
            for (String line : lines) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    entries.add(new Entry(
                        obj.getString("code"),
                        obj.getString("name"),
                        Market.valueOf(obj.getString("market"))));
                } catch (Exception e) {
                    LOG.warn("Failed to parse stock name cache entry: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read stock name cache, will fetch: {}", e.getMessage());
            fetchFromEastMoney();
        }
    }

    private void fetchFromEastMoney() {
        try {
            var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            int page = 1;
            while (true) {
                String url = EASTMONEY_URL.replace("pn=1", "pn=" + page);
                var req = HttpRequest.newBuilder().uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", "https://quote.eastmoney.com/")
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                JsonObject root = JsonUtils.parseObject(resp.body());
                if (root == null) break;
                JsonObject data = root.getObject("data");
                if (data == null) break;
                var diff = data.get("diff");
                if (!(diff instanceof JsonArray arr) || arr.isEmpty()) break;

                for (int i = 0; i < arr.size(); i++) {
                    JsonObject item = arr.getObject(i);
                    if (item == null) continue;
                    String code = item.getString("f12");
                    String name = item.getString("f14");
                    if (code == null || name == null || code.isBlank() || name.isBlank()) continue;
                    Market market = Market.detect(code);
                    entries.add(new Entry(code, name, market));
                }

                // Check if there are more pages
                Integer total = data.getInt("total");
                if (total != null && entries.size() >= total) break;
                page++;
            }

            // Write cache
            var sb = new StringBuilder();
            for (var e : entries) {
                sb.append("{\"code\":\"").append(e.code)
                  .append("\",\"name\":\"").append(escapeJson(e.name))
                  .append("\",\"market\":\"").append(e.market.name())
                  .append("\"}\n");
            }
            Files.createDirectories(cacheFile.getParent());
            Files.writeString(cacheFile, sb.toString());

        } catch (Exception e) {
            LOG.warn("Failed to fetch stock list from East Money: {}", e.getMessage());
        }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

}
