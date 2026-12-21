package com.jujin.harness.market.service;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.client.EmRateLimiter;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.store.StockEnrichmentStore;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
 *   ├─ 查 stock_enrichment（旧库/无库模式：stock_info.jsonl）→ 回写内存缓存
 *   └─ 在线补查东财 f127（行业）→ 写缓存 + 落库（含分类历史 stock_industry_history）
 * </pre>
 *
 * <p>行业在线来源 = 东财 push2 {@code qt/stock/get} 的 f127 字段（零鉴权，单只查询），
 * 概念标签由 {@code ConceptBlocksAdapter} 提供；本类负责行业归属的缓存与持久化。
 * 逐只查询带 5 分钟 TTL 内存缓存 + SQLite 持久化（无库测试/离线工具沿用 JSONL）。
 *
 * <h3>缓存共享</h3>
 * 通过 {@link #peekCache} / {@link #putCache} 与其他组件共享 enrich 缓存，
 * 避免同一诊断中重复查询。
 */
public final class StockInfoEnricher {

    private static final Logger LOG = LoggerFactory.getLogger(StockInfoEnricher.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);


    private final Path infoFile;
    private final HttpClientFacade http;
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;
    /** null = 无库兼容模式（沿用 stock_info.jsonl）。 */
    private final StockEnrichmentStore enrichmentStore;

    /** 富化缓存 — code → (industry, conceptTags, createdAt)。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    /** 测试/无库场景：只写 JSONL。 */
    public StockInfoEnricher(HttpClientFacade http) {
        this(http, null, null);
    }

    /** 测试/无库兼容场景（沿用 JSONL）。 */
    public StockInfoEnricher(HttpClientFacade http,
                             com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this(http, industryHistory, null);
    }

    @Inject
    public StockInfoEnricher(HttpClientFacade http,
                             com.jujin.harness.market.store.IndustryHistoryStore industryHistory,
                             StockEnrichmentStore enrichmentStore) {
        this.infoFile = com.jujin.harness.kernel.DataLayout.cacheDir().resolve("stock_info.jsonl");
        this.http = http;
        this.industryHistory = industryHistory;
        this.enrichmentStore = enrichmentStore;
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


    /** 预热缓存 — 生产路径从 stock_enrichment 加载（表空时导入旧 JSONL）；无库模式沿用文件。 */
    public void warmup() {
        if (enrichmentStore != null) {
            if (enrichmentStore.count(Market.CN) == 0) {
                if (industryHistory != null) {
                    // 旧变更历史优先；当前缓存作为首次观测基线（enrichedAt 作为生效日）。
                    industryHistory.importJsonl(infoFile.resolveSibling("stock_info_history.jsonl"));
                    industryHistory.importJsonl(infoFile);
                }
                int imported = importLegacyJsonlToStore();
                if (imported > 0) {
                    LOG.info("stock_enrichment imported {} entries from legacy {}",
                        imported, infoFile.getFileName());
                }
            }
            int count = loadCacheFromStore();
            LOG.info("Enricher warmed up: {} entries from stock_enrichment", count);
            return;
        }
        if (industryHistory != null) {
            // 旧变更历史优先；当前缓存作为首次观测基线（enrichedAt 作为生效日）。
            industryHistory.importJsonl(infoFile.resolveSibling("stock_info_history.jsonl"));
            industryHistory.importJsonl(infoFile);
        }
        if (!Files.exists(infoFile)) return;
        try {
            int count = 0;
            for (String line : Files.readAllLines(infoFile)) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    var parsed = parseLegacyEntry(line);
                    if (parsed != null) {
                        cache.put(parsed.code, parsed.entry);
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

    private record ParsedLegacy(String code, CacheEntry entry) {}

    private ParsedLegacy parseLegacyEntry(String line) {
        JsonObject obj = JsonUtils.parseObject(line);
        if (obj == null) return null;
        String code = obj.getString("code");
        if (code == null) return null;
        String industry = obj.getString("industry");
        JsonArray tagsArr = obj.getArray("conceptTags");
        List<String> tags = new ArrayList<>();
        if (tagsArr != null) {
            for (int i = 0; i < tagsArr.size(); i++) tags.add(tagsArr.getString(i));
        }
        Instant createdAt;
        try {
            String ts = obj.getString("enrichedAt");
            createdAt = ts != null ? Instant.parse(ts) : Instant.now();
        } catch (Exception e) {
            createdAt = Instant.now();
        }
        return new ParsedLegacy(code, new CacheEntry(industry != null ? industry : "",
            tags, createdAt));
    }

    /** 旧 stock_info.jsonl → stock_enrichment 一次性导入（表空时）。 */
    private int importLegacyJsonlToStore() {
        if (enrichmentStore == null || !Files.exists(infoFile)) return 0;
        int n = 0;
        try {
            for (String line : Files.readAllLines(infoFile)) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    var parsed = parseLegacyEntry(line);
                    if (parsed == null) continue;
                    enrichmentStore.upsert(parsed.code, Market.CN,
                        parsed.entry.industry(), parsed.entry.conceptTags(),
                        parsed.entry.createdAt());
                    n++;
                } catch (Exception e) {
                    LOG.debug("Skipping corrupt legacy enrich entry: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.debug("No legacy enrich cache to import: {}", e.getMessage());
        }
        return n;
    }

    private int loadCacheFromStore() {
        int count = 0;
        for (var e : enrichmentStore.loadAll(Market.CN).values()) {
            cache.put(e.code(), new CacheEntry(
                e.industry() != null ? e.industry() : "",
                e.conceptTags() != null ? e.conceptTags() : List.of(),
                e.enrichedAt() != null ? e.enrichedAt() : Instant.now()));
            count++;
        }
        return count;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 在线查询与持久化
    // ═══════════════════════════════════════════════════════════════

    /** 单只股票在线补查行业（东财 f127）。失败返回 null。 */
    /**
     * 在线富化：行业（f127）+ 概念标签（F10 ssbk 所属板块）。
     *
     * <p>2026-11-15 修复：此前只取 f127、概念标签硬编码为空列表——注释写
     * "由 ConceptBlocksAdapter 提供" 但实际从未接线，导致 stock_info.jsonl
     * 全量无 conceptTags（sectorHeatReady 恒 0）。现在同一方法内直接取
     * F10 CoreConception 的 ssbk 板块名。
     */
    private CacheEntry fetchIndustryOnline(String code) {
        String secid = com.jujin.harness.market.TickerNormalizer.eastMoneySecid(code);
        String industry = null;
        try {
            JsonObject root = emGet("/api/qt/stock/get?secid=" + secid + "&fields=f57,f58,f127");
            JsonObject data = root != null ? root.getObject("data") : null;
            industry = data != null ? data.getString("f127") : null;
        } catch (Exception e) {
            LOG.debug("Industry fetch failed for {}: {}", code, e.getMessage());
        }
        List<String> conceptTags = fetchConceptTagsF10(code);
        if ((industry == null || industry.isBlank()) && conceptTags.isEmpty()) return null;
        // 行业兜底：f127 拉取偶发失败（host 轮换）时用 F10 首个板块名
        // （ssbk 排序把行业板块放最前：食品饮料/银行/电力设备）。
        if (industry == null || industry.isBlank()) industry = conceptTags.get(0);
        return new CacheEntry(industry, conceptTags, Instant.now());
    }

    /**
     * 东财 F10 核心题材 ssbk（所属板块名）→ 概念标签。
     * 主源已从停服的 /api/qt/slist/get 换到 F10 PageAjax（2026-11-15）。
     */
    private List<String> fetchConceptTagsF10(String code) {
        String market = com.jujin.harness.market.TickerNormalizer.eastMoneyF10Prefix(code);
        String url = "https://emweb.securities.eastmoney.com/PC_HSF10/CoreConception/PageAjax"
            + "?code=" + market + code;
        try {
            EmRateLimiter.INSTANCE.acquire();
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://emweb.securities.eastmoney.com/")
                .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return List.of();
            JsonObject root = JsonUtils.parseObject(resp.body());
            JsonArray arr = root != null ? root.getArray("ssbk") : null;
            if (arr == null || arr.isEmpty()) return List.of();
            var tags = new ArrayList<String>();
            for (int i = 0; i < Math.min(arr.size(), 12); i++) {
                var it = arr.getObject(i);
                String name = it != null ? it.getString("BOARD_NAME") : null;
                if (name != null && !name.isBlank() && !tags.contains(name)) tags.add(name);
            }
            return tags;
        } catch (Exception e) {
            LOG.debug("F10 concept tags failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /** 东财 push2 统一访问 — host 轮换 + EmRateLimiter 1s 限流。 */
    /** 东财 push2 统一访问（host 轮换 + 1s 限流 + Referer）；只接受 200。 */
    private JsonObject emGet(String pathAndQuery) throws IOException, InterruptedException {
        return com.jujin.harness.market.client.EmHttp.getJson(http, pathAndQuery, null);
    }

    private void persist(String code, CacheEntry entry) {
        persistAll(Map.of(code, entry));
    }

    /** 批量持久化 — 生产路径写 stock_enrichment + 分类历史；无库模式一次性重写 JSONL。 */
    private void persistAll(Map<String, CacheEntry> entries) {
        if (enrichmentStore != null) {
            persistAllDb(entries);
            return;
        }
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
                String old = all.get(e.getKey());
                if (old == null || changed(old, e.getValue())) {
                    appendHistory(e.getKey(), e.getValue());
                    if (industryHistory != null) {
                        var v = e.getValue();
                        if ((v.industry() != null && !v.industry().isBlank())
                                || !v.conceptTags().isEmpty()) {
                            industryHistory.record(e.getKey(), v.industry(), v.conceptTags(),
                                v.createdAt().atZone(java.time.ZoneId.of("Asia/Shanghai"))
                                    .toLocalDate());
                        }
                    }
                }
                all.put(e.getKey(), lineFor(e.getKey(), e.getValue()));
            }
            Files.createDirectories(infoFile.getParent());
            Files.writeString(infoFile, String.join("\n", all.values()) + "\n");
        } catch (IOException e) {
            LOG.debug("Failed to persist enrich entries ({}): {}", entries.size(), e.getMessage());
        }
    }

    /** DB 模式持久化：快照 upsert 到 stock_enrichment；变化时写分类历史（含概念标签）。 */
    private void persistAllDb(Map<String, CacheEntry> entries) {
        for (var e : entries.entrySet()) {
            String code = e.getKey();
            CacheEntry fresh = e.getValue();
            String freshInd = fresh.industry() != null ? fresh.industry() : "";
            List<String> freshTags = fresh.conceptTags() != null ? fresh.conceptTags() : List.of();
            var oldOpt = enrichmentStore.get(code, Market.CN);
            boolean isChanged = oldOpt.isEmpty()
                || !freshInd.equals(oldOpt.get().industry() != null ? oldOpt.get().industry() : "")
                || !freshTags.equals(oldOpt.get().conceptTags() != null
                    ? oldOpt.get().conceptTags() : List.of());
            if (isChanged && industryHistory != null
                    && (!freshInd.isBlank() || !freshTags.isEmpty())) {
                industryHistory.record(code, freshInd, freshTags,
                    fresh.createdAt().atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate());
            }
            enrichmentStore.upsert(code, Market.CN, freshInd, freshTags, fresh.createdAt());
        }
    }

    /** 行业/概念标签变化时追加一条历史分类，供按日期回放使用。 */
    private void appendHistory(String code, CacheEntry entry) {
        try {
            var tags = new StringBuilder("[");
            for (int i = 0; i < entry.conceptTags().size(); i++) {
                if (i > 0) tags.append(",");
                tags.append("\"").append(DataUtils.escapeJson(entry.conceptTags().get(i))).append("\"");
            }
            tags.append("]");
            String line = "{\"code\":\"" + code
                + "\",\"industry\":\"" + DataUtils.escapeJson(entry.industry())
                + "\",\"conceptTags\":" + tags
                + ",\"effectiveFrom\":\"" + entry.createdAt() + "\"}\n";
            Path history = infoFile.resolveSibling("stock_info_history.jsonl");
            Files.createDirectories(history.getParent());
            Files.writeString(history, line, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception e) {
            LOG.debug("Failed to append stock info history: {}", e.getMessage());
        }
    }

    private static boolean changed(String oldLine, CacheEntry fresh) {
        try {
            var o = JsonUtils.parseObject(oldLine);
            if (o == null) return true;
            if (!fresh.industry().equals(o.getString("industry"))) return true;
            var arr = o.getArray("conceptTags");
            var oldTags = new ArrayList<String>();
            if (arr != null) for (int i = 0; i < arr.size(); i++) oldTags.add(arr.getString(i));
            return !oldTags.equals(fresh.conceptTags());
        } catch (Exception e) {
            return true;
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
