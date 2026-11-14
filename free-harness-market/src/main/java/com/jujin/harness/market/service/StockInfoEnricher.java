package com.jujin.harness.market.service;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.client.EmRateLimiter;
import com.jujin.harness.market.http.AgentHttpClient;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 股票富化引擎 — 行业和概念标签的缓存与持久化层。
 *
 * <h3>数据流</h3>
 * <pre>
 * enrich(code)
 *   ├─ 查内存缓存 (ConcurrentHashMap, TTL 5min)
 *   ├─ 查 stock_info.jsonl → 回写内存缓存
 *   └─ 在线补查东财 f127（行业）→ 写缓存 + 落盘
 * </pre>
 *
 * <p>行业在线来源 = 东财 push2 {@code qt/stock/get} 的 f127 字段（零鉴权，单只查询），
 * 概念标签由 {@code ConceptBlocksAdapter} 提供；本类负责行业归属的缓存与持久化。
 * 逐只查询带 5 分钟 TTL 内存缓存 + stock_info.jsonl 落盘，重复查询零 API。
 *
 * <h3>缓存共享</h3>
 * 通过 {@link #peekCache} / {@link #putCache} 与其他组件共享 enrich 缓存，
 * 避免同一诊断中重复查询。
 */
public final class StockInfoEnricher {

    private static final Logger LOG = LoggerFactory.getLogger(StockInfoEnricher.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    /** 东财 push2 可用 host 轮换表 — push2 网络不通时回退 push2delay。 */
    private static final String[] EASTMONEY_HOSTS = {
        "https://push2.eastmoney.com",
        "https://push2delay.eastmoney.com",
    };

    private final Path infoFile;
    private final AgentHttpClient http;

    /** 富化缓存 — code → (industry, conceptTags, createdAt)。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Inject
    public StockInfoEnricher(AgentHttpClient http) {
        this.infoFile = com.jujin.harness.market.DataLayout.cacheDir().resolve("stock_info.jsonl");
        this.http = http;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 富化缓存条目 — 行业名称 + 概念标签列表 + 创建时间。
     */
    public record CacheEntry(String industry, List<String> conceptTags, Instant createdAt) {
        boolean isExpired() {
            return Duration.between(createdAt, Instant.now()).compareTo(CACHE_TTL) > 0;
        }
    }

    /**
     * 富化一只股票 — 内存缓存 → stock_info.jsonl → 在线补查东财 f127。
     *
     * <p>行业在线源 = 东财 push2（零鉴权，走 {@code EmRateLimiter} 1s 限流）。
     * 查询失败返回空条目（不抛异常），上层按空行业降级。
     */
    public CacheEntry enrich(StockIdentity stock) {
        if (stock == null || stock.market() != Market.CN) {
            return new CacheEntry("", List.of(), Instant.now());
        }
        String code = stock.code();
        var cached = cache.get(code);
        if (cached != null && !cached.isExpired()) return cached;

        CacheEntry entry = fetchIndustryOnline(code);
        if (entry != null) {
            cache.put(code, entry);
            persist(code, entry);
            return entry;
        }
        // 在线查询失败 — 缓存空条目防抖（TTL 内不再重试）
        var empty = new CacheEntry("", List.of(), Instant.now());
        cache.put(code, empty);
        return empty;
    }

    /**
     * 查询富化缓存 — 不触发 API 调用。
     *
     * @param code 股票代码
     * @return 未过期的缓存条目，未命中或已过期返回 null
     */
    public CacheEntry peekCache(String code) {
        var e = cache.get(code);
        return (e != null && !e.isExpired()) ? e : null;
    }

    /**
     * 回填富化缓存 — 供其他组件共享其查询结果。
     * 已有未过期缓存时跳过写入。
     */
    public void putCache(String code, String industry, List<String> conceptTags) {
        // 已有未过期缓存且 tags 齐 → 不覆盖；tags 空（历史无标签条目）→ 允许补写
        var existing = peekCache(code);
        if (existing != null && existing.conceptTags() != null
                && !existing.conceptTags().isEmpty()) return;
        var entry = new CacheEntry(
            industry != null ? industry : "",
            conceptTags != null ? conceptTags : List.of(),
            Instant.now());
        cache.put(code, entry);
        persist(code, entry);
    }

    /** 预热缓存 — 从 stock_info.jsonl 加载已有富化数据。 */
    public void warmup() {
        if (!Files.exists(infoFile)) return;
        try {
            int count = 0;
            for (String line : Files.readAllLines(infoFile)) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String code = obj.getString("code");
                    String industry = obj.getString("industry");
                    JsonArray tagsArr = obj.getArray("conceptTags");
                    List<String> tags = new ArrayList<>();
                    if (tagsArr != null) {
                        for (int i = 0; i < tagsArr.size(); i++)
                            tags.add(tagsArr.getString(i));
                    }
                    if (code != null) {
                        Instant createdAt;
                        try {
                            String ts = obj.getString("enrichedAt");
                            createdAt = ts != null ? Instant.parse(ts) : Instant.now();
                        } catch (Exception e) {
                            createdAt = Instant.now();
                        }
                        cache.put(code, new CacheEntry(
                            industry != null ? industry : "", tags, createdAt));
                        count++;
                    }
                } catch (Exception e) {
                    LOG.debug("Skipping corrupt enrich entry: {}", e.getMessage());
                }
            }
            LOG.info("Enricher warmed up: {} entries from {}", count, infoFile.getFileName());
        } catch (IOException e) {
            LOG.debug("No enrich cache to warm up: {}", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 在线查询与持久化
    // ═══════════════════════════════════════════════════════════════

    /** 单只股票在线补查行业（东财 f127）。失败返回 null。 */
    private CacheEntry fetchIndustryOnline(String code) {
        String secid = code.startsWith("6") ? "1." + code : "0." + code;
        try {
            JsonObject root = emGet("/api/qt/stock/get?secid=" + secid + "&fields=f57,f58,f127");
            JsonObject data = root != null ? root.getObject("data") : null;
            String industry = data != null ? data.getString("f127") : null;
            if (industry == null || industry.isBlank()) return null;
            return new CacheEntry(industry, List.of(), Instant.now());
        } catch (Exception e) {
            LOG.debug("Industry fetch failed for {}: {}", code, e.getMessage());
            return null;
        }
    }

    /** 东财 push2 统一访问 — host 轮换 + EmRateLimiter 1s 限流。 */
    private JsonObject emGet(String pathAndQuery) throws IOException, InterruptedException {
        IOException last = null;
        for (String host : EASTMONEY_HOSTS) {
            try {
                EmRateLimiter.INSTANCE.acquire();
                var req = HttpRequest.newBuilder().uri(URI.create(host + pathAndQuery))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", "https://quote.eastmoney.com/")
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    last = new IOException("HTTP " + resp.statusCode());
                    continue;
                }
                return JsonUtils.parseObject(resp.body());
            } catch (IOException e) {
                last = e;
                LOG.debug("eastmoney {} failed: {}", host, e.getMessage());
            }
        }
        throw last;
    }

    private void persist(String code, CacheEntry entry) {
        persistAll(Map.of(code, entry));
    }

    /** 批量落盘 — 一次性重写整个 jsonl（单条写入复用）。 */
    private void persistAll(Map<String, CacheEntry> entries) {
        try {
            var all = new LinkedHashMap<String, String>();
            if (Files.exists(infoFile)) {
                for (String line : Files.readAllLines(infoFile)) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    try {
                        JsonObject obj = JsonUtils.parseObject(line);
                        String c = obj.getString("code");
                        if (c != null) all.put(c, line);
                    } catch (Exception ignored) {}
                }
            }
            for (var e : entries.entrySet()) {
                all.put(e.getKey(), lineFor(e.getKey(), e.getValue()));
            }
            Files.createDirectories(infoFile.getParent());
            Files.writeString(infoFile, String.join("\n", all.values()) + "\n");
        } catch (IOException e) {
            LOG.debug("Failed to persist enrich entries ({}): {}", entries.size(), e.getMessage());
        }
    }

    private static String lineFor(String code, CacheEntry entry) {
        var tags = new StringBuilder("[");
        for (int i = 0; i < entry.conceptTags.size(); i++) {
            if (i > 0) tags.append(",");
            tags.append("\"").append(DataUtils.escapeJson(entry.conceptTags.get(i))).append("\"");
        }
        tags.append("]");
        return "{\"code\":\"" + code
            + "\",\"industry\":\"" + DataUtils.escapeJson(entry.industry)
            + "\",\"conceptTags\":" + tags
            + ",\"enrichedAt\":\"" + entry.createdAt + "\"}";
    }
}
