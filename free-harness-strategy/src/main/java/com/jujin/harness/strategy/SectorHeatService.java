package com.jujin.harness.strategy;
import com.jujin.harness.market.cache.SectorCache;

import com.jujin.harness.market.service.StockInfoEnricher;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 板块热度服务 — 从 sector JSONL 快照中读取各板块涨跌幅，
 * 匹配股票的概念标签，提供板块热度打分。
 *
 * <p>用于动量评分中给个股叠加板块热度加权：
 * {@code momentum_adj = momentum_raw * (1 + sectorHeat * 0.3)}
 */
public final class SectorHeatService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorHeatService.class);

    private final Path marketDir;
    private final Path infoFile;
    private final Path historyFile;
    /** 生产路径：stock_enrichment + stock_industry_history（均注入时启用）；测试无库模式走 JSONL。 */
    private final com.jujin.harness.market.store.StockEnrichmentStore enrichmentStore;
    private final com.jujin.harness.market.store.IndustryHistoryStore historyStore;
    private final boolean dbMode;

    /** 板块热度缓存：板块名 → SectorEntry。TTL 由调用方控制。 */
    private volatile Map<String, SectorEntry> heatCache;
    private volatile LocalDate heatDate;

    /** 概念标签缓存: code → List<tag>。懒加载，首次访问时全量读入内存。 */
    private final ConcurrentHashMap<String, List<String>> conceptTagsCache = new ConcurrentHashMap<>();
    /** 历史分类: code → (effectiveFrom, tags)，按日期选择当时有效的标签。 */
    private final ConcurrentHashMap<String, List<TagVersion>> conceptTagHistory = new ConcurrentHashMap<>();
    private volatile boolean historyLoaded;

    /** 历史窗口缓存：同一回测日内数千只股票复用同一份板块历史，避免逐股读 JSONL。 */
    private volatile LocalDate historyFrom;
    private volatile LocalDate historyTo;
    private volatile Map<LocalDate, Map<String, SectorEntry>> historyCache;

    /** 测试/无库兼容模式：概念标签与历史从 JSONL 读取。 */
    public SectorHeatService() {
        this(null, null);
    }

    /**
     * 生产路径：注入 SQLite 富化/分类历史 Store（stock_enrichment / stock_industry_history）。
     * 读侧路径仍保留 cacheDir/sectors 板块快照（JSONL 可重抓）。
     */
    @Inject
    public SectorHeatService(com.jujin.harness.market.store.StockEnrichmentStore enrichmentStore,
                             com.jujin.harness.market.store.IndustryHistoryStore historyStore) {
        this.marketDir = com.jujin.harness.kernel.DataLayout.cacheDir().resolve("sectors");
        this.infoFile = com.jujin.harness.kernel.DataLayout.cacheDir().resolve("stock_info.jsonl");
        this.historyFile = com.jujin.harness.kernel.DataLayout.cacheDir()
            .resolve("stock_info_history.jsonl");
        this.enrichmentStore = enrichmentStore;
        this.historyStore = historyStore;
        this.dbMode = enrichmentStore != null && historyStore != null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 获取某只股票的板块热度因子 [0.0~1.0]。
     * 返回值可直接作为乘数叠加到动量评分上。
     *
     * @param code 股票代码
     * @return 板块热度系数 0.0~1.0（0 = 无数据/无板块，1 = 最热板块）
     */
    public double getStockSectorHeat(String code) {
        return getStockSectorHeat(code, null);
    }

    /** 回测安全版本：asOf 非 null 时只使用 ≤ asOf 的板块数据。 */
    public double getStockSectorHeat(String code, java.time.LocalDate asOf) {
        var heat = getHeatAsOf(asOf);
        if (heat.isEmpty()) return 0;
        return bestChangeForStockValue(code, heat, asOf).orElse(0.0);
    }

    /**
     * 返回股票实际匹配到的板块涨跌幅。空值表示没有板块快照或没有标签匹配，
     * 与板块实际下跌（负数）区分开。
     */
    public OptionalDouble getStockSectorHeatValue(String code, java.time.LocalDate asOf) {
        var heat = getHeatAsOf(asOf);
        if (heat.isEmpty()) return OptionalDouble.empty();
        return bestChangeForStockValue(code, heat, asOf);
    }

    /**
     * 与个股同一窗口的板块累计收益（复利）。用于 MOMENTUM_LEADERSHIP，避免拿
     * 个股 20 日收益去减板块单日涨跌幅。窗口内任一交易日无法匹配板块即返回空，
     * 由调用方记为缺项，而不是按剩余天数拼出一个不完整收益。
     */
    public OptionalDouble getStockSectorReturn(String code, LocalDate from, LocalDate to) {
        var detail = getStockSectorReturnDetail(code, from, to);
        return detail.available() ? OptionalDouble.of(detail.value()) : OptionalDouble.empty();
    }

    /** 板块累计收益及覆盖明细：有效交易日、缺失日、不可用原因。 */
    public SectorReturnDetail getStockSectorReturnDetail(String code, LocalDate from, LocalDate to) {
        if (code == null || from == null || to == null || to.isBefore(from)) {
            return new SectorReturnDetail(false, 0, 0, 0, List.of(), "invalid_range");
        }
        var expectedDays = new ArrayList<LocalDate>();
        for (var d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (com.jujin.harness.market.TradingCalendar.isTradingDay(
                    d, com.jujin.harness.market.Market.CN)) {
                expectedDays.add(d);
            }
        }
        if (expectedDays.size() < 2) {
            return new SectorReturnDetail(false, 0, expectedDays.size(), 0,
                List.of(), "insufficient_trading_days");
        }
        var tags = loadConceptTags(code, to);
        var tagsAtStart = loadConceptTags(code, from);
        if (tags == null || tags.isEmpty()) {
            return new SectorReturnDetail(false, 0, expectedDays.size(), 0,
                List.of(), "no_concept_tags");
        }
        if (!tags.equals(tagsAtStart)) {
            return new SectorReturnDetail(false, 0, expectedDays.size(), 0,
                List.of(), "classification_changed");
        }
        var history = cachedSectorHistory(from, to);
        var present = new TreeSet<>(history.keySet());
        var missingDays = expectedDays.stream().filter(d -> !present.contains(d)).toList();
        if (!missingDays.isEmpty()) {
            return new SectorReturnDetail(false, 0, expectedDays.size(),
                expectedDays.size() - missingDays.size(), missingDays, "missing_sector_days");
        }

        double best = Double.NEGATIVE_INFINITY;
        int bestValid = 0;
        var bestMissing = new ArrayList<LocalDate>();
        for (String tag : tags) {
            double cumulative = 1.0;
            int valid = 1; // 起点日只要求有快照，不把涨跌幅计入窗口
            var tagMissing = new ArrayList<LocalDate>();
            for (int i = 1; i < expectedDays.size(); i++) {
                var day = expectedDays.get(i);
                var entry = findMatchingSector(history.get(day), tag);
                if (entry == null) {
                    tagMissing.add(day);
                } else {
                    cumulative *= (1.0 + entry.changePct);
                    valid++;
                }
            }
            if (tagMissing.isEmpty()) {
                best = Math.max(best, cumulative - 1.0);
                bestValid = expectedDays.size();
            } else if (best == Double.NEGATIVE_INFINITY) {
                bestValid = Math.max(bestValid, valid);
                bestMissing = new ArrayList<>(tagMissing);
            }
        }
        return best == Double.NEGATIVE_INFINITY
            ? new SectorReturnDetail(false, 0, expectedDays.size(), bestValid,
                bestMissing, "tag_missing_days")
            : new SectorReturnDetail(true, best, expectedDays.size(),
                bestValid, List.of(), "");
    }

    public record SectorReturnDetail(boolean available, double value, int expectedDays,
                                     int validDays, List<LocalDate> missingDays, String reason) {
        public SectorReturnDetail {
            missingDays = missingDays == null ? List.of() : List.copyOf(missingDays);
            reason = reason == null ? "" : reason;
        }
    }

    private synchronized Map<LocalDate, Map<String, SectorEntry>> cachedSectorHistory(
            LocalDate from, LocalDate to) {
        if (from.equals(historyFrom) && to.equals(historyTo) && historyCache != null) {
            return historyCache;
        }
        var loaded = loadSectorHistory(from, to);
        historyFrom = from;
        historyTo = to;
        historyCache = loaded;
        return loaded;
    }

    /** 读取 [from,to] 每个交易日的板块快照；同日多文件取条目最全的一份。 */
    private Map<LocalDate, Map<String, SectorEntry>> loadSectorHistory(LocalDate from, LocalDate to) {
        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) return Map.of();
        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null) return Map.of();
        var byDate = new TreeMap<LocalDate, Map<String, SectorEntry>>();
        for (var f : files) {
            try {
                var lines = Files.readAllLines(f.toPath());
                for (String line : lines) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    try {
                        var obj = JsonUtils.parseObject(line);
                        var ds = obj.getString("date");
                        if (ds == null) continue;
                        var date = LocalDate.parse(ds);
                        if (date.isBefore(from) || date.isAfter(to)) continue;
                        var snapshot = obj.getArray("snapshot");
                        if (snapshot == null || snapshot.isEmpty()) continue;
                        var parsed = parseSnapshot(snapshot);
                        var existing = byDate.get(date);
                        if (existing == null || parsed.size() > existing.size()) {
                            byDate.put(date, parsed);
                        }
                    } catch (Exception ignored) { }
                }
            } catch (Exception e) {
                LOG.debug("Sector history read failed {}: {}", f.getName(), e.getMessage());
            }
        }
        return byDate;
    }

    public double getStockSectorRank(String code) {
        return getStockSectorRank(code, null);
    }

    /** 回测安全版本。 */
    public double getStockSectorRank(String code, java.time.LocalDate asOf) {
        var heat = getHeatAsOf(asOf);
        if (heat.isEmpty()) return 0.5;
        return bestRankForStock(code, heat, asOf);
    }

    private OptionalDouble bestChangeForStockValue(String code, Map<String, SectorEntry> heat,
                                                   LocalDate asOf) {
        var tags = loadConceptTags(code, asOf);
        if (tags == null || tags.isEmpty()) return OptionalDouble.empty();
        double best = Double.NEGATIVE_INFINITY;
        boolean matched = false;
        for (String tag : tags) {
            var entry = findMatchingSector(heat, tag);
            if (entry != null && entry.changePct > best) {
                best = entry.changePct;
                matched = true;
            }
        }
        return matched ? OptionalDouble.of(best) : OptionalDouble.empty();
    }

    private double bestRankForStock(String code, Map<String, SectorEntry> heat, LocalDate asOf) {
        var tags = loadConceptTags(code, asOf);
        if (tags == null || tags.isEmpty()) return 0.5;
        double best = 0.5;
        for (String tag : tags) {
            var entry = findMatchingSector(heat, tag);
            if (entry != null && entry.rankPercentile > best) best = entry.rankPercentile;
        }
        return best;
    }


    /** 回测安全版本：asOf 非 null 时只使用 ≤ asOf 的板块数据。 */
    public Map<String, Object> getHeatMapAsOf(java.time.LocalDate asOf) {
        var heat = getHeatAsOf(asOf);
        var result = new LinkedHashMap<String, Object>();
        result.put("date", heatDate != null ? heatDate.toString() : "");
        List<Map<String, Object>> list = new ArrayList<>();
        for (var e : heat.entrySet()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("name", e.getKey());
            m.put("changePct", e.getValue().changePct);
            m.put("rankPercentile", e.getValue().rankPercentile);
            m.put("leader", e.getValue().leader);
            list.add(m);
        }
        list.sort((a, b) -> Double.compare(
            (Double) b.get("changePct"), (Double) a.get("changePct")));
        result.put("sectors", list);
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private Map<String, SectorEntry> getHeatAsOf(java.time.LocalDate asOf) {
        if (asOf == null) {
            if (heatCache != null && heatDate != null && heatDate.equals(com.jujin.harness.market.TimeUtils.nowCn()))
                return heatCache;
            return loadHeat();
        }
        // Backtest-safe: load sector data with date ≤ asOf
        return loadHeatAsOf(asOf);
    }

    private synchronized Map<String, SectorEntry> loadHeat() {
        Map<String, SectorEntry> best = Map.of();
        LocalDate bestDate = null;

        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) {
            LOG.warn("Sector dir not found: {}", marketDir);
            return best;
        }

        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null || files.length == 0) {
            LOG.warn("No sector files found in {}", marketDir);
            return best;
        }
        LOG.info("Loading sector heat from {} files", files.length);

        for (var f : files) {
            try {
                var lines = Files.readAllLines(f.toPath());
                LOG.info("  file {}: {} lines", f.getName(), lines.size());
                if (lines.isEmpty()) continue;
                var last = lines.get(lines.size() - 1).strip();
                if (last.isBlank()) continue;

                var obj = JsonUtils.parseObject(last);
                var dateStr = obj.getString("date");
                if (dateStr == null) continue;
                var date = LocalDate.parse(dateStr);

                var snapshot = obj.getArray("snapshot");
                LOG.info("  snapshot entries: {}", snapshot != null ? snapshot.size() : "null");
                if (snapshot == null || snapshot.isEmpty()) continue;

                var parsed = parseSnapshot(snapshot);
                LOG.info("  {} sectors from {} (date={})", parsed.size(), f.getName(), date);
                // 选日期最新且条目最多的
                if (bestDate == null || date.isAfter(bestDate) || (date.equals(bestDate) && parsed.size() > best.size())) {
                    best = parsed;
                    bestDate = date;
                }
            } catch (Exception e) {
                LOG.warn("Failed to load sector file {}: {}", f.getName(), e.getMessage());
            }
        }

        if (!best.isEmpty()) {
            heatCache = best;
            heatDate = bestDate;
            LOG.info("Sector heat loaded: {} sectors from {}", best.size(), bestDate);
        } else {
            LOG.warn("Sector heat NOT loaded - no data found");
        }
        return heatCache != null ? heatCache : Map.of();
    }

    private Map<String, SectorEntry> parseSnapshot(JsonArray snapshot) {
        int total = snapshot.size();
        var map = new LinkedHashMap<String, SectorEntry>();

        for (int i = 0; i < total; i++) {
            var obj = snapshot.getObject(i);
            if (obj == null) continue;
            var name = obj.getString("name");
            if (name == null || name.isBlank()) continue;
            var change = obj.getDouble("changePct");
            var leader = obj.getString("leader");
            // 口径统一（2026-11-23）：快照里 changePct 一律是百分比（7.74 = 7.74%），
            // 这里转成小数供打分。不要再做"多数 >1 才当百分比"的猜测——安静的行情日
            // （全部 <1%）会被误判成小数，再被下面 >0.5 的兜底清零。
            double changePct = (change != null ? change : 0) / 100.0;
            // 兜底: 归一化后 |涨跌幅| > 50% 视为坏数据
            if (Math.abs(changePct) > 0.5) changePct = 0;
            map.put(name, new SectorEntry(name, changePct,
                total > 0 ? (double) (total - i) / total : 0.5,
                leader != null ? leader : ""));
        }
        return map;
    }

    private SectorEntry findMatchingSector(Map<String, SectorEntry> heat, String tag) {
        // 子串匹配：概念标签 → 板块名
        for (var entry : heat.entrySet()) {
            if (entry.getKey().contains(tag) || tag.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 从 stock_info.jsonl 读取概念标签（优先走内存缓存）。 */
    public List<String> getConceptTags(String code) { return loadConceptTags(code, null); }

    /** 按 asOf 选择当时有效的概念标签；无历史记录时回退当前缓存。 */
    public List<String> getConceptTags(String code, LocalDate asOf) {
        return loadConceptTags(code, asOf);
    }

    /** 板块快照目录 cacheDir/sectors/*.jsonl 内容指纹（按文件名排序 hash 内容；变化即失效）。 */
    public String sectorFilesFingerprint() {
        try {
            if (!Files.isDirectory(marketDir)) return "missing";
            var sb = new StringBuilder();
            var files = new java.util.ArrayList<Path>();
            try (var s = Files.list(marketDir)) {
                for (Path p : s.toList()) {
                    if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jsonl")) {
                        files.add(p);
                    }
                }
            }
            files.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
            for (Path f : files) {
                long size = Files.size(f);
                String mtime = Files.getLastModifiedTime(f).toInstant().toString();
                String digest = FactorEngine.contentDigest(f, size, mtime);
                sb.append(f.getFileName()).append('|').append(size).append('|')
                    .append(digest).append('\n');
            }
            return sha256HexText(sb.toString());
        } catch (Exception e) {
            return "error";
        }
    }

    /**
     * 分类历史指纹（P1-C）：确定性哈希 stock_info_history.jsonl 与 stock_info.jsonl 内容
     * （文件不存在用稳定空值）；文件内容变更即变化。
     */
    public String taxonomyFingerprint(LocalDate asOf) {
        if (dbMode) {
            try {
                String material = enrichmentStore.fingerprintMaterial(
                        com.jujin.harness.market.Market.CN)
                    + historyStore.fingerprintMaterial(com.jujin.harness.market.Market.CN);
                if (!material.isBlank()) return sha256HexText(material);
            } catch (Exception e) {
                LOG.debug("taxonomyFingerprint db read failed: {}", e.getMessage());
            }
        }
        var sb = new StringBuilder();
        for (Path f : List.of(historyFile, infoFile)) {
            sb.append(f.getFileName()).append(':');
            try {
                if (Files.isRegularFile(f)) {
                    long size = Files.size(f);
                    String mtime = Files.getLastModifiedTime(f).toInstant().toString();
                    sb.append(size).append(':')
                        .append(FactorEngine.contentDigest(f, size, mtime));
                } else {
                    sb.append("missing");
                }
            } catch (Exception e) {
                sb.append("error:").append(e.getClass().getSimpleName()).append(':')
                    .append(Integer.toHexString(String.valueOf(e.getMessage()).hashCode()));
            }
            sb.append('\n');
        }
        return sha256HexText(sb.toString());
    }

    private static String sha256HexBytes(byte[] bytes) {
        try {
            var d = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(bytes));
        }
    }

    private static String sha256HexText(String text) {
        return sha256HexBytes(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 清空跨回测内存缓存（热度/概念标签/历史/行业历史），下一次按需懒加载。 */
    public void resetRunCaches() {
        heatCache = null;
        heatDate = null;
        conceptTagsCache.clear();
        conceptTagHistory.clear();
        historyCache = null;
        historyFrom = null;
        historyTo = null;
        historyLoaded = false;
    }

    private List<String> loadConceptTags(String code, LocalDate asOf) {
        if (asOf != null) {
            ensureHistoryLoaded();
            var versions = conceptTagHistory.get(code);
            if (versions == null || versions.isEmpty()) {
                // 历史 asOf 无该股概念历史记录：不得回退当前 stock_info cache（未来函数），返回空
                return List.of();
            }
            List<String> chosen = null;
            for (var v : versions) {
                if (!v.effectiveFrom().isAfter(asOf)) chosen = v.tags();
                else break;
            }
            return chosen != null ? chosen : List.of();
        }
        var cached = conceptTagsCache.get(code);
        if (cached != null) return cached;
        loadAllConceptTags();
        return conceptTagsCache.getOrDefault(code, List.of());
    }

    static LocalDate parseEffectiveFrom(String ds) {
        String t = ds.strip();
        if (t.indexOf('T') >= 0 || t.endsWith("Z") || t.indexOf('+') > 0) {
            try {
                return java.time.Instant.parse(t)
                    .atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
            } catch (Exception ignored) {
                try {
                    return java.time.OffsetDateTime.parse(t)
                        .atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
                } catch (Exception ignored2) { /* fall through */ }
            }
        }
        return LocalDate.parse(t.substring(0, 10));
    }

    private void ensureHistoryLoaded() {
        if (historyLoaded) return;
        synchronized (this) {
            if (historyLoaded) return;
            if (dbMode) {
                try {
                    var hist = historyStore.conceptHistory(
                        com.jujin.harness.market.Market.CN);
                    if (!hist.isEmpty()) {
                        for (var en : hist.entrySet()) {
                            var versions = new ArrayList<TagVersion>();
                            for (var v : en.getValue()) {
                                versions.add(new TagVersion(v.effectiveDate(), v.conceptTags()));
                            }
                            conceptTagHistory.put(en.getKey(), versions);
                        }
                        for (var vals : conceptTagHistory.values()) {
                            vals.sort(java.util.Comparator.comparing(TagVersion::effectiveFrom));
                        }
                        historyLoaded = true;
                        LOG.info("Loaded {} concept-tag history entries from stock_industry_history",
                            conceptTagHistory.size());
                        return;
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to load concept-tag history from DB: {}", e.getMessage());
                }
                if (!Files.exists(historyFile)) {
                    historyLoaded = true;
                    return;
                }
            }
            if (!Files.exists(historyFile)) return;
            try {
                var parsedMap = new java.util.HashMap<String, List<TagVersion>>();
                for (String line : Files.readAllLines(historyFile)) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    var obj = JsonUtils.parseObject(line);
                    String code = obj.getString("code");
                    String ds = obj.getString("effectiveFrom");
                    if (code == null || ds == null || ds.isBlank()) continue;
                    var arr = obj.getArray("conceptTags");
                    if (arr == null) continue;
                    var tags = new ArrayList<String>();
                    for (int i = 0; i < arr.size(); i++) tags.add(arr.getString(i));
                    var effective = parseEffectiveFrom(ds);
                    parsedMap.computeIfAbsent(code, k -> new ArrayList<>())
                        .add(new TagVersion(effective, List.copyOf(tags)));
                }
                conceptTagHistory.putAll(parsedMap);
                for (var vals : conceptTagHistory.values()) {
                    vals.sort(java.util.Comparator.comparing(TagVersion::effectiveFrom));
                }
                historyLoaded = true;
                LOG.info("Loaded {} concept-tag history entries", conceptTagHistory.size());
            } catch (Exception e) {
                LOG.warn("Failed to load concept-tag history: {}", e.getMessage());
            }
        }
    }

    private record TagVersion(LocalDate effectiveFrom, List<String> tags) {}

    /** 全量加载概念标签到内存。线程安全，只加载一次。 */
    private void loadAllConceptTags() {
        if (!conceptTagsCache.isEmpty()) return; // 已加载
        synchronized (this) {
            if (!conceptTagsCache.isEmpty()) return; // double-check
            if (dbMode) {
                try {
                    var all = enrichmentStore.loadAll(com.jujin.harness.market.Market.CN);
                    if (!all.isEmpty()) {
                        for (var e : all.values()) {
                            List<String> tags = e.conceptTags() != null
                                ? e.conceptTags() : List.<String>of();
                            conceptTagsCache.put(e.code(), List.copyOf(tags));
                        }
                        LOG.info("Loaded {} stock concept tags from stock_enrichment",
                            conceptTagsCache.size());
                        return;
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to load concept tags from DB: {}", e.getMessage());
                }
            }
            if (!Files.exists(infoFile)) return;
            try {
                for (String line : Files.readAllLines(infoFile)) {
                    line = line.strip();
                    if (line.isBlank()) continue;
                    var obj = JsonUtils.parseObject(line);
                    var code = obj.getString("code");
                    if (code == null) continue;
                    var arr = obj.getArray("conceptTags");
                    if (arr == null || arr.isEmpty()) {
                        conceptTagsCache.put(code, List.of());
                        continue;
                    }
                    var tags = new ArrayList<String>();
                    for (int i = 0; i < arr.size(); i++)
                        tags.add(arr.getString(i));
                    conceptTagsCache.put(code, List.copyOf(tags));
                }
                LOG.info("Loaded {} stock concept tags into memory", conceptTagsCache.size());
            } catch (Exception e) {
                LOG.warn("Failed to load concept tags: {}", e.getMessage());
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 回测安全：加载 ≤ asOf 的最新板块数据。 */
    private Map<String, SectorEntry> loadHeatAsOf(java.time.LocalDate asOf) {
        Map<String, SectorEntry> best = Map.of();
        java.time.LocalDate bestDate = null;
        var dir = marketDir.toFile();
        if (!dir.exists() || !dir.isDirectory()) return best;
        var files = dir.listFiles((d, n) -> n.endsWith(".jsonl"));
        if (files == null) return best;
        for (var f : files) {
            try {
                var lines = Files.readAllLines(f.toPath());
                for (int i = lines.size() - 1; i >= 0; i--) {
                    var obj = JsonUtils.parseObject(lines.get(i).strip());
                    var dateStr = obj.getString("date");
                    if (dateStr == null) continue;
                    var date = java.time.LocalDate.parse(dateStr);
                    if (date.isAfter(asOf)) continue;
                    var snapshot = obj.getArray("snapshot");
                    if (snapshot == null || snapshot.isEmpty()) continue;
                    var parsed = parseSnapshot(snapshot);
                    if (bestDate == null || date.isAfter(bestDate)) {
                        best = parsed; bestDate = date;
                    }
                    break;
                }
            } catch (Exception e) { /* skip */ }
        }
        return best;
    }

    public record SectorEntry(String name, double changePct, double rankPercentile, String leader) {}
}
