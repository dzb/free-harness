package com.jujin.agent.data;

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

/**
 * 股票富化引擎 — 按需加载行业和概念标签，管理富化数据缓存与持久化。
 *
 * <h3>单一职责</h3>
 * StockInfoEnricher 只管一件事：给一只已知的股票补全行业和概念标签。
 * 不对股票是否存在做出判断——那是 {@link StockInfoIndex} 的工作。
 *
 * <h3>数据流</h3>
 * <pre>
 * enrich(code)
 *   ├─ 查内存缓存 (ConcurrentHashMap, TTL 5min)
 *   ├─ 查 stock_info.jsonl
 *   └─ 调用 FuyaoClient → 回写缓存 + 持久化
 * </pre>
 *
 * <h3>缓存共享</h3>
 * 通过 {@link #peekCache} / {@link #putCache} 与 {@code FuyaoDataAdapter}
 * 共享 enrich 缓存，避免同一诊断中重复调用 Fuyao API。
 *
 * <h3>依赖</h3>
 * 仅依赖 FuyaoClient 和文件系统。不依赖 StockInfoIndex。
 */
public final class StockInfoEnricher {

    private static final Logger LOG = LoggerFactory.getLogger(StockInfoEnricher.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);

    private final FuyaoClient fuyaoClient;
    private final Path infoFile;

    /** 富化缓存 — code → (industry, conceptTags, createdAt)。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    @Inject
    public StockInfoEnricher(@Inject("appDir") Path baseDir, @Inject FuyaoClient fuyaoClient) {
        this.fuyaoClient = fuyaoClient;
        this.infoFile = baseDir.resolve("market").resolve("stock_info.jsonl");
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 富化缓存条目 — 行业名称 + 概念标签列表 + 创建时间。
     * 公开类型，供 FuyaoDataAdapter 共享缓存。
     */
    public record CacheEntry(String industry, List<String> conceptTags, Instant createdAt) {
        boolean isExpired() {
            return Duration.between(createdAt, Instant.now()).compareTo(CACHE_TTL) > 0;
        }
    }

    /**
     * 富化一只股票 — 懒加载行业和概念标签。
     *
     * <p>查询顺序：内存缓存 → stock_info.jsonl → FuyaoClient API。
     * CN 市场之外的股票直接返回空结果。
     */
    public CacheEntry enrich(StockIdentity stock) {
        String code = stock.code();
        // 1. 内存缓存
        var cached = cache.get(code);
        if (cached != null && !cached.isExpired()) return cached;

        // 2. FuyaoClient（仅 CN）
        if (stock.market() == Market.CN) {
            try {
                String industry = "";
                List<String> conceptTags = List.of();

                var ind = fuyaoClient.fetchIndustry(code);
                if (ind != null) industry = ind.name();

                var concepts = fuyaoClient.fetchConcepts(code);
                if (!concepts.isEmpty()) {
                    conceptTags = concepts.stream()
                        .map(FuyaoClient.ConceptTag::name).toList();
                }

                var entry = new CacheEntry(industry, conceptTags, Instant.now());
                cache.put(code, entry);
                persist(code, entry);
                return entry;

            } catch (Exception e) {
                LOG.debug("Enrich failed for {}: {}", code, e.getMessage());
            }
        }

        // 3. 非 CN 或无数据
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
     * 回填富化缓存 — 供 FuyaoDataAdapter 共享其 API 调用结果。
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
