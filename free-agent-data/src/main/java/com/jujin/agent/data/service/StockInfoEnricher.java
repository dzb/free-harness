package com.jujin.agent.data.service;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import com.jujin.agent.data.adapter.ConceptBlocksAdapter;
import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.StockIdentity;

/**
 * 股票富化引擎 — 行业和概念标签的缓存与持久化层。
 *
 * <h3>数据流</h3>
 * <pre>
 * enrich(code)
 *   ├─ 查内存缓存 (ConcurrentHashMap, TTL 5min)
 *   └─ 查 stock_info.jsonl → 回写内存缓存
 * </pre>
 *
 * <p>行业/概念标签的在线来源已切换为东财（{@code ConceptBlocksAdapter}）；
 * 同花顺 Fuyao API 已废（404），本类仅负责缓存与持久化既有数据。
 *
 * <h3>缓存共享</h3>
 * 通过 {@link #peekCache} / {@link #putCache} 与其他组件共享 enrich 缓存，
 * 避免同一诊断中重复查询。
 */
public final class StockInfoEnricher {

    private static final Logger LOG = LoggerFactory.getLogger(StockInfoEnricher.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    private final Path infoFile;

    /** 富化缓存 — code → (industry, conceptTags, createdAt)。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Inject
    public StockInfoEnricher(@Inject("appDir") Path baseDir) {
        this.infoFile = baseDir.resolve("market").resolve("stock_info.jsonl");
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
     * 富化一只股票 — 查内存缓存 + stock_info.jsonl。
     *
     * <p>在线富化来源已废（Fuyao 404），标签由东财 ConceptBlocksAdapter 提供；
     * 本方法仅回读已持久化的富化数据，未命中返回空条目。
     */
    public CacheEntry enrich(StockIdentity stock) {
        String code = stock.code();
        // 1. 内存缓存
        var cached = cache.get(code);
        if (cached != null && !cached.isExpired()) return cached;
        // 2. 非 CN 或无在线源 — 返回空条目并缓存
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
        if (peekCache(code) != null) return; // 已有未过期缓存，不覆盖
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
    // 内部 — 持久化
    // ═══════════════════════════════════════════════════════════════

    private void persist(String code, CacheEntry entry) {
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
            var tags = new StringBuilder("[");
            for (int i = 0; i < entry.conceptTags.size(); i++) {
                if (i > 0) tags.append(",");
                tags.append("\"").append(DataUtils.escapeJson(entry.conceptTags.get(i))).append("\"");
            }
            tags.append("]");
            String newLine = "{\"code\":\"" + code
                + "\",\"industry\":\"" + DataUtils.escapeJson(entry.industry)
                + "\",\"conceptTags\":" + tags
                + ",\"enrichedAt\":\"" + entry.createdAt + "\"}";
            all.put(code, newLine);

            Files.createDirectories(infoFile.getParent());
            Files.writeString(infoFile, String.join("\n", all.values()) + "\n");
        } catch (IOException e) {
            LOG.debug("Failed to persist enrich entry for {}: {}", code, e.getMessage());
        }
    }
}
