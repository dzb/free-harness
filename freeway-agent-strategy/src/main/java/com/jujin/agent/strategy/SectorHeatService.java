package com.jujin.agent.strategy;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.StockInfoEnricher;
import com.jujin.freeway.commons.json.JsonArray;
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
 * 板块热度服务 — 从 sector JSONL 快照中读取各板块涨跌幅，
 * 匹配股票的概念标签，提供板块热度打分。
 *
 * <p>用于动量评分中给个股叠加板块热度加权：
 * {@code momentum_adj = momentum_raw * (1 + sectorHeat * 0.3)}
 */
public final class SectorHeatService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorHeatService.class);

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final Path marketDir;
    private final Path infoFile;

    /** 板块热度缓存：板块名 → SectorEntry。TTL 由调用方控制。 */
    private volatile Map<String, SectorEntry> heatCache;
    private volatile LocalDate heatDate;

    /** 概念标签缓存: code → List<tag>。懒加载，首次访问时全量读入内存。 */
    private final ConcurrentHashMap<String, List<String>> conceptTagsCache = new ConcurrentHashMap<>();

    @Inject
    public SectorHeatService(@Inject("appDir") Path baseDir,
                              StockInfoIndex stockInfoIndex,
                              StockInfoEnricher stockInfoEnricher) {
        this.marketDir = baseDir.resolve("market/sectors");
        this.infoFile = baseDir.resolve("market/stock_info.jsonl");
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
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
        var heat = getLatestHeat();
        if (heat.isEmpty()) return 0;

        var tags = loadConceptTags(code);
        if (tags == null || tags.isEmpty()) return 0;

        double bestChange = 0;
        for (String tag : tags) {
            var entry = findMatchingSector(heat, tag);
            if (entry != null && entry.changePct > bestChange) {
                bestChange = entry.changePct;
            }
        }
        return bestChange;
    }

    /**
     * 获取某只股票的板块热度排名百分位 [0.0~1.0]。
     * 0.0 = 最差板块，1.0 = 最好板块。
     */
    public double getStockSectorRank(String code) {
        var heat = getLatestHeat();
        if (heat.isEmpty()) return 0.5;

        var tags = loadConceptTags(code);
        if (tags == null || tags.isEmpty()) return 0.5;

        double bestRank = 0.5;
        for (String tag : tags) {
            var entry = findMatchingSector(heat, tag);
            if (entry != null && entry.rankPercentile > bestRank) {
                bestRank = entry.rankPercentile;
            }
        }
        return bestRank;
    }

    /** 获取当前板块热力全景（用于外部查询和展示）。 */
    public Map<String, Object> getHeatMap() {
        var heat = getLatestHeat();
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

    private Map<String, SectorEntry> getLatestHeat() {
        if (heatCache != null && heatDate != null
            && heatDate.equals(LocalDate.now())) {
            return heatCache;
        }
        return loadHeat();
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

        // 检测格式: 如果多数条目的绝对值 > 1，则是百分比格式
        double sampleSum = 0;
        for (int i = 0; i < Math.min(total, 10); i++) {
            var s = snapshot.getObject(i);
            if (s != null) {
                var v = s.getDouble("changePct");
                if (v != null) sampleSum += Math.abs(v);
            }
        }
        boolean isPercent = (sampleSum / Math.min(total, 10)) > 1.0;

        for (int i = 0; i < total; i++) {
            var obj = snapshot.getObject(i);
            if (obj == null) continue;
            var name = obj.getString("name");
            if (name == null || name.isBlank()) continue;
            var change = obj.getDouble("changePct");
            var leader = obj.getString("leader");
            double changePct = change != null ? change : 0;
            if (isPercent) changePct = changePct / 100.0;
            // 兜底: 如果归一化后绝对值仍 > 0.5，截断（数据异常）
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
    public List<String> getConceptTags(String code) { return loadConceptTags(code); }
    private List<String> loadConceptTags(String code) {
        // 缓存命中
        var cached = conceptTagsCache.get(code);
        if (cached != null) return cached;

        // 缓存未命中 → 全量加载到缓存
        loadAllConceptTags();
        return conceptTagsCache.getOrDefault(code, List.of());
    }

    /** 全量加载概念标签到内存。线程安全，只加载一次。 */
    private void loadAllConceptTags() {
        if (!conceptTagsCache.isEmpty()) return; // 已加载
        synchronized (this) {
            if (!conceptTagsCache.isEmpty()) return; // double-check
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

    public record SectorEntry(String name, double changePct, double rankPercentile, String leader) {}
}
