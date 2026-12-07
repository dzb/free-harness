package com.jujin.harness.market.service;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.client.EmRateLimiter;
import com.jujin.harness.market.http.HttpClientFacade;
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
    private final HttpClientFacade http;
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;

    /** 富化缓存 — code → (industry, conceptTags, createdAt)。 */
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    /** 测试/无库场景：只写 JSONL。 */
    public StockInfoEnricher(HttpClientFacade http) {
        this(http, null);
    }

    @Inject
    public StockInfoEnricher(HttpClientFacade http,
                             com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this.infoFile = com.jujin.harness.kernel.DataLayout.cacheDir().resolve("stock_info.jsonl");
        this.http = http;
        this.industryHistory = industryHistory;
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


    /** 预热缓存 — 从 stock_info.jsonl 加载已有富化数据。 */
    public void warmup() {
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
                String old = all.get(e.getKey());
                if (old == null || changed(old, e.getValue())) {
                    appendHistory(e.getKey(), e.getValue());
                    if (industryHistory != null && e.getValue().industry() != null
                            && !e.getValue().industry().isBlank()) {
                        industryHistory.record(e.getKey(), e.getValue().industry(),
                            e.getValue().createdAt().atZone(java.time.ZoneId.systemDefault())
                                .toLocalDate());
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
