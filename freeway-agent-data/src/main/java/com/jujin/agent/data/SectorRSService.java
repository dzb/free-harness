package com.jujin.agent.data;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.db.SectorCache.SectorDay;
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
 * 板块 RS 加速度计算服务 — 从行业板块历史快照计算 60→10 天相对强弱加速度。
 *
 * <p>加速度 = 最近 10 天平均 RS − 前 50 天平均 RS。
 * RS = 行业板块日涨跌幅 − 基准指数(000905)日涨跌幅。
 *
 * <p>正值 = 板块在走强（从冷转暖），负值 = 板块仍在走弱。
 *
 * <p>数据源优先级: eastmoney_industry → derived_industry → eastmoney_concept
 */
public final class SectorRSService {

    private static final Logger LOG = LoggerFactory.getLogger(SectorRSService.class);

    private final SectorCache sectorCache;
    private final KlineStore klineStore;
    private final Path baseDir;

    /** 缓存 per asOf: sectorName → RS_accel 0-100 */
    private volatile LocalDate cacheDate;
    private volatile Map<String, Double> sectorAccelCache;
    private volatile boolean cacheFailed;

    /** 股票 → 行业 映射（懒加载） */
    private volatile Map<String, String> stockIndustryCache;
    /** 股票 → 概念标签 映射（懒加载） */
    private volatile Map<String, List<String>> stockConceptCache;

    private static final String BENCHMARK = "000905";
    private static final int LOOKBACK_DAYS = 100;
    private static final int RECENT_WINDOW = 10;
    private static final int MIN_DAYS = 10;

    // 归一化参数: 假设 RS_accel 原始值范围 [-0.05, +0.05]
    private static final double ACCEL_RANGE = 0.05;

    @Inject
    public SectorRSService(SectorCache sectorCache, KlineStore klineStore,
                           @Inject("appDir") Path baseDir) {
        this.sectorCache = sectorCache;
        this.klineStore = klineStore;
        this.baseDir = baseDir;
    }

    // ═══════════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════════

    /**
     * 获取某只股票的板块 RS 加速度 (0-100).
     *
     * @param code 股票代码
     * @param asOf 基准日期
     * @return 0=板块深度恶化, 50=中性/无数据, 100=板块快速转暖
     */
    public double getStockRSAccel(String code, LocalDate asOf) {
        ensureCache(asOf);
        if (sectorAccelCache == null || sectorAccelCache.isEmpty()) return 50;

        // 获取股票所属行业
        String industry = getIndustry(code);
        if (industry != null && !industry.isBlank()) {
            Double accel = sectorAccelCache.get(industry);
            if (accel != null) return accel;
            // 模糊匹配
            for (var e : sectorAccelCache.entrySet()) {
                if (e.getKey().contains(industry) || industry.contains(e.getKey())) {
                    return e.getValue();
                }
            }
        }

        // fallback: 概念标签
        var concepts = getConceptTags(code);
        if (concepts != null && !concepts.isEmpty()) {
            double best = 50;
            for (String tag : concepts) {
                Double accel = sectorAccelCache.get(tag);
                if (accel != null && accel != 50) {
                    best = Math.max(best, accel);
                }
                // 模糊匹配
                if (accel == null) {
                    for (var e : sectorAccelCache.entrySet()) {
                        if (e.getKey().contains(tag) || tag.contains(e.getKey())) {
                            best = Math.max(best, e.getValue());
                            break;
                        }
                    }
                }
            }
            return best;
        }

        return 50; // 无匹配 → 中性
    }

    /** 获取板块 RS 加速度全貌（用于调试）。 */
    public Map<String, Object> getSectorAccelMap(LocalDate asOf) {
        ensureCache(asOf);
        var result = new LinkedHashMap<String, Object>();
        result.put("date", asOf.toString());
        List<Map<String, Object>> list = new ArrayList<>();
        if (sectorAccelCache != null) {
            for (var e : sectorAccelCache.entrySet()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("sector", e.getKey());
                m.put("rsAccel", e.getValue());
                list.add(m);
            }
            list.sort((a, b) -> Double.compare(
                (Double) b.get("rsAccel"), (Double) a.get("rsAccel")));
        }
        result.put("sectors", list);
        return result;
    }

    // ═══════════════════════════════════════════════════════════════════
    // 缓存构建
    // ═══════════════════════════════════════════════════════════════════

    private void ensureCache(LocalDate asOf) {
        if (cacheDate != null && cacheDate.equals(asOf)) return;
        if (cacheFailed) return; // 避免重复失败
        synchronized (this) {
            if (cacheDate != null && cacheDate.equals(asOf)) return;
            if (cacheFailed) return;
            try {
                var computed = computeSectorAccel(asOf);
                if (!computed.isEmpty()) {
                    sectorAccelCache = Collections.unmodifiableMap(computed);
                    cacheDate = asOf;
                    cacheFailed = false;
                    LOG.info("SectorRSService: computed {} sector accels for {}",
                        computed.size(), asOf);
                } else {
                    cacheFailed = true;
                    LOG.warn("SectorRSService: no sector data for {}, returning neutral", asOf);
                }
            } catch (Exception e) {
                cacheFailed = true;
                LOG.warn("SectorRSService failed for {}: {}", asOf, e.getMessage());
            }
        }
    }

    private Map<String, Double> computeSectorAccel(LocalDate asOf) {
        LocalDate from = asOf.minusDays(LOOKBACK_DAYS);

        // 获取基准指数 K 线（两条路径共享）
        var benchChanges = buildBenchmarkChanges(from, asOf);
        if (benchChanges == null) return Map.of();

        // 尝试路径1: SectorCache
        var days = tryLoadSectorHistory(from, asOf);
        if (days.size() >= MIN_DAYS) {
            var data = buildDailyChangesFromSectorDays(days);
            if (data != null) {
                return computeAccelFromDailyChanges(data.dailyChanges, data.tradingDays, data.allSectors, benchChanges);
            }
        }

        // 路径2: 从 K-line 推导（不依赖外部数据，覆盖任意历史区间）
        if (days.size() < MIN_DAYS) {
            LOG.info("SectorRSService: deriving industry changes from K-lines for {}", asOf);
            var klineData = buildDailyIndustryChangesFromKlines(from, asOf);
            if (klineData != null && !klineData.dailyChanges.isEmpty()) {
                return computeAccelFromDailyChanges(klineData.dailyChanges, klineData.tradingDays, klineData.allSectors, benchChanges);
            }
        }

        LOG.warn("SectorRSService: no sector data for {}, returning neutral", asOf);
        return Map.of();
    }

    // ═══════════════════════════════════════════════════════════════════
    // 从 SectorCache 构建逐日板块变动
    // ═══════════════════════════════════════════════════════════════════

    private DailyChangeData buildDailyChangesFromSectorDays(List<SectorDay> days) {
        days.sort(Comparator.comparing(SectorDay::date));
        // 同日期去重
        var deduped = new ArrayList<SectorDay>();
        for (int i = 0; i < days.size(); i++) {
            if (i + 1 < days.size() && days.get(i).date().equals(days.get(i + 1).date())) continue;
            deduped.add(days.get(i));
        }
        var allSectors = new LinkedHashSet<String>();
        var tradingDays = new ArrayList<LocalDate>();
        var dailyChanges = new ArrayList<Map<String, Double>>();
        for (var day : deduped) {
            Map<String, Double> changes = new HashMap<>();
            for (var s : day.sectors()) {
                changes.put(s.name(), s.changePct());
                allSectors.add(s.name());
            }
            tradingDays.add(day.date());
            dailyChanges.add(changes);
        }
        return new DailyChangeData(allSectors, tradingDays, dailyChanges);
    }

    // ═══════════════════════════════════════════════════════════════════
    // 从 K-line 推导行业日涨跌幅（股票分类聚合）
    // ═══════════════════════════════════════════════════════════════════

    /** Kline 推导缓存: industry → TreeMap<date, avgReturn> */
    private volatile Map<String, NavigableMap<LocalDate, Double>> industryReturnCache;
    private volatile LocalDate klineCacheFrom;
    private volatile LocalDate klineCacheTo;

    /**
     * 按行业从 K-line 聚合日涨跌幅，无需外部数据源。
     *
     * 效率优化：
     * - 预计算一次，后续复用 industryReturnCache
     * - 每行业最多取 20 只成分股（按代码排序近似抽样）
     * - 行业成分 <5 只跳过（样本太少无统计意义）
     */
    private DailyChangeData buildDailyIndustryChangesFromKlines(LocalDate from, LocalDate to) {
        ensureIndustryReturnCache(from, to);
        if (industryReturnCache == null || industryReturnCache.isEmpty()) return null;

        var allSectors = new LinkedHashSet<String>();
        var tradingDays = new ArrayList<LocalDate>();
        var dailyChanges = new ArrayList<Map<String, Double>>();

        // 收集所有交易日
        var allTradingDays = new TreeSet<LocalDate>();
        for (var returns : industryReturnCache.values()) {
            allTradingDays.addAll(returns.navigableKeySet());
        }
        // 只取 [from, to] 范围内的交易日
        for (LocalDate d : allTradingDays) {
            if (!d.isBefore(from) && !d.isAfter(to)) tradingDays.add(d);
        }
        Collections.sort(tradingDays);

        if (tradingDays.size() < MIN_DAYS) return null;

        // 逐日构建 industry → changePct 映射
        for (LocalDate d : tradingDays) {
            Map<String, Double> changes = new HashMap<>();
            for (var entry : industryReturnCache.entrySet()) {
                Double ret = entry.getValue().get(d);
                if (ret != null) {
                    changes.put(entry.getKey(), ret);
                    allSectors.add(entry.getKey());
                }
            }
            dailyChanges.add(changes);
        }

        return new DailyChangeData(allSectors, tradingDays, dailyChanges);
    }

    /** 懒加载 Kline 推导的概念板块日回报时间序列（增量扩展，避免回测重复计算）。 */
    private void ensureIndustryReturnCache(LocalDate from, LocalDate to) {
        if (industryReturnCache != null && klineCacheFrom != null
            && !from.isBefore(klineCacheFrom) && !to.isAfter(klineCacheTo)) {
            return;
        }
        synchronized (this) {
            if (industryReturnCache != null && klineCacheFrom != null
                && !from.isBefore(klineCacheFrom) && !to.isAfter(klineCacheTo)) {
                return;
            }

            // 已有缓存 → 只扩展新时间段，不必全量重算
            if (industryReturnCache != null && !industryReturnCache.isEmpty()
                    && klineCacheFrom != null && klineCacheTo != null
                    && !from.isBefore(klineCacheFrom)) {
                extendIndustryReturnCache(to);
                return;
            }

            LOG.info("SectorRSService: pre-computing sector returns from K-lines [{}, {}]", from, to);
            long t0 = System.currentTimeMillis();
            ensureStockMaps();

            // 用 conceptTags 构建分类群组（industry 字段不可用）
            Map<String, List<String>> groups = new LinkedHashMap<>();
            if (stockConceptCache != null && !stockConceptCache.isEmpty()) {
                for (var e : stockConceptCache.entrySet()) {
                    String code = e.getKey();
                    for (String tag : e.getValue()) {
                        if (tag != null && !tag.isBlank()) {
                            groups.computeIfAbsent(tag, k -> new ArrayList<>()).add(code);
                        }
                    }
                }
                LOG.info("SectorRSService: built {} concept groups from {} stocks",
                    groups.size(), stockConceptCache.size());
            }
            if (groups.isEmpty()) {
                LOG.warn("SectorRSService: no concept tag groups to compute from");
                return;
            }

            // 取最多 20 只成分股/组，仅保留 5≤组≤500 的组
            int totalStocksToQuery = 0;
            Map<String, List<String>> sampled = new LinkedHashMap<>();
            for (var e : groups.entrySet()) {
                List<String> codes = e.getValue();
                if (codes.size() < 5 || codes.size() > 500) continue;
                Collections.sort(codes);
                var sub = codes.size() > 20 ? codes.subList(0, 20) : codes;
                sampled.put(e.getKey(), new ArrayList<>(sub));
                totalStocksToQuery += sub.size();
            }
            LOG.info("SectorRSService: {} groups, {} stocks to query",
                sampled.size(), totalStocksToQuery);

            industryReturnCache = computeGroupReturns(sampled, from, to);
            klineCacheFrom = from;
            klineCacheTo = to;
            long elapsed = System.currentTimeMillis() - t0;
            LOG.info("SectorRSService: K-line pre-compute done: {} groups, {}ms",
                industryReturnCache.size(), elapsed);
        }
    }

    /** 增量扩展：已有缓存时，只计算新时间段并合并。 */
    private void extendIndustryReturnCache(LocalDate to) {
        if (!to.isAfter(klineCacheTo)) return;
        LocalDate extendFrom = klineCacheTo.plusDays(1);
        LOG.info("SectorRSService: extending cache [{}, {}]", extendFrom, to);
        long t0 = System.currentTimeMillis();

        // 从已有缓存中提取采样组
        var sampled = new LinkedHashMap<String, List<String>>();
        for (var e : industryReturnCache.entrySet()) {
            // 组名 → 需要从 stockConceptCache 反查（只在首次计算时记录采样）
        }
        // 简化：从 stockConceptCache 重建采样（缓存中存股票列表更高效，但这里直接重查）
        // 限制每组的采样规模以保持扩展快速
        var newData = computeGroupReturns(sampledFromConceptCache(20), extendFrom, to);
        if (newData.isEmpty()) {
            klineCacheTo = to; // 即使无新数据也更新边界（避免反复尝试）
            return;
        }

        // 合并新数据到已有缓存
        for (var e : newData.entrySet()) {
            var existing = industryReturnCache.get(e.getKey());
            if (existing != null) {
                existing.putAll(e.getValue());
            } else {
                industryReturnCache.put(e.getKey(), e.getValue());
            }
        }
        klineCacheTo = to;
        long elapsed = System.currentTimeMillis() - t0;
        LOG.info("SectorRSService: cache extension done: +{} days, {}ms",
            java.time.temporal.ChronoUnit.DAYS.between(extendFrom, to), elapsed);
    }

    /** 从概念标签缓存中采样成分股。 */
    private Map<String, List<String>> sampledFromConceptCache(int maxPerGroup) {
        var sampled = new LinkedHashMap<String, List<String>>();
        if (stockConceptCache == null || stockConceptCache.isEmpty()) return sampled;
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (var e : stockConceptCache.entrySet()) {
            for (String tag : e.getValue()) {
                if (tag != null && !tag.isBlank())
                    groups.computeIfAbsent(tag, k -> new ArrayList<>()).add(e.getKey());
            }
        }
        for (var e : groups.entrySet()) {
            if (e.getValue().size() < 5 || e.getValue().size() > 500) continue;
            Collections.sort(e.getValue());
            sampled.put(e.getKey(), e.getValue().size() > maxPerGroup
                ? new ArrayList<>(e.getValue().subList(0, maxPerGroup)) : new ArrayList<>(e.getValue()));
        }
        return sampled;
    }

    /** 对采样组查询 K-line，计算组内每日平均回报。 */
    private Map<String, NavigableMap<LocalDate, Double>> computeGroupReturns(
            Map<String, List<String>> sampled, LocalDate from, LocalDate to) {
        Map<String, NavigableMap<LocalDate, List<Double>>> raw = new LinkedHashMap<>();
        for (var e : sampled.entrySet()) {
            String group = e.getKey();
            for (String code : e.getValue()) {
                try {
                    var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY, from, to);
                    if (bars == null || bars.size() < 2) continue;
                    for (int i = 1; i < bars.size(); i++) {
                        double prev = bars.get(i - 1).close().doubleValue();
                        double cur = bars.get(i).close().doubleValue();
                        if (prev > 0) {
                            double ret = (cur - prev) / prev;
                            LocalDate d = bars.get(i).date();
                            raw.computeIfAbsent(group, k -> new TreeMap<>())
                                .computeIfAbsent(d, k -> new ArrayList<>()).add(ret);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        // 取每日均值
        Map<String, NavigableMap<LocalDate, Double>> result = new LinkedHashMap<>();
        for (var e : raw.entrySet()) {
            var avgReturns = new TreeMap<LocalDate, Double>();
            for (var de : e.getValue().entrySet()) {
                double avg = de.getValue().stream()
                    .mapToDouble(Double::doubleValue).average().orElse(0);
                avgReturns.put(de.getKey(), avg);
            }
            if (avgReturns.size() >= MIN_DAYS) {
                result.put(e.getKey(), avgReturns);
            }
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════════
    // 公共加速度计算（两条数据源共享）
    // ═══════════════════════════════════════════════════════════════════

    /**
     * 从逐日行业变动数据计算每个板块的 RS 加速度。
     *
     * @param dailyChanges List<Map<industryName, changePct>> 按日期顺序排列
     * @param tradingDays  dailyChanges 对应的交易日（同序）
     * @param allSectors   所有行业名
     * @param benchChanges Map<date, benchmarkChange>
     */
    private Map<String, Double> computeAccelFromDailyChanges(
            List<Map<String, Double>> dailyChanges,
            List<LocalDate> tradingDays,
            Set<String> allSectors,
            Map<LocalDate, Double> benchChanges) {
        int totalDays = Math.min(dailyChanges.size(), tradingDays.size());
        Map<String, Double> result = new HashMap<>();

        for (String sector : allSectors) {
            List<Double> rsList = new ArrayList<>();
            for (int i = 0; i < totalDays; i++) {
                Double sectorChg = dailyChanges.get(i).get(sector);
                Double benchChg = benchChanges.get(tradingDays.get(i));
                if (sectorChg != null && benchChg != null) {
                    rsList.add(sectorChg - benchChg);
                }
            }

            if (rsList.size() < MIN_DAYS) continue;

            int n = rsList.size();
            int recent = Math.min(RECENT_WINDOW, n / 3);
            if (recent < 5) recent = 5;

            double avgRecent = 0;
            for (int i = n - recent; i < n; i++) avgRecent += rsList.get(i);
            avgRecent /= recent;

            double avgPrior = 0;
            int priorCount = n - recent;
            for (int i = 0; i < priorCount; i++) avgPrior += rsList.get(i);
            avgPrior /= priorCount;

            double accelRaw = avgRecent - avgPrior;
            double norm = 50 + (accelRaw / ACCEL_RANGE) * 50;
            norm = Math.max(0, Math.min(100, norm));

            result.put(sector, norm);
        }

        return result;
    }

    // ═══════════════════════════════════════════════════════════════════
    // 基准指数
    // ═══════════════════════════════════════════════════════════════════

    /** 构建基准指数日涨跌幅映射。返回 null = 数据不足。 */
    private Map<LocalDate, Double> buildBenchmarkChanges(LocalDate from, LocalDate to) {
        var benchBars = klineStore.query(BENCHMARK, Market.CN, KlineStore.Period.DAILY, from, to);
        if (benchBars == null || benchBars.size() < MIN_DAYS) return null;
        Map<LocalDate, Double> changes = new HashMap<>();
        for (int i = 1; i < benchBars.size(); i++) {
            double prev = benchBars.get(i - 1).close().doubleValue();
            double cur = benchBars.get(i).close().doubleValue();
            if (prev > 0) {
                changes.put(benchBars.get(i).date(), (cur - prev) / prev);
            }
        }
        return changes;
    }

    /** 中间数据结构：逐日行业变动一览。 */
    private record DailyChangeData(
        Set<String> allSectors,
        List<LocalDate> tradingDays,
        List<Map<String, Double>> dailyChanges
    ) {}

    // ═══════════════════════════════════════════════════════════════════
    // 数据源选择
    // ═══════════════════════════════════════════════════════════════════

    private List<SectorDay> tryLoadSectorHistory(LocalDate from, LocalDate to) {
        // 1. eastmoney_industry
        var days = sectorCache.query("eastmoney", "industry", from, to);
        if (days.size() >= MIN_DAYS) {
            LOG.debug("SectorRSService: using eastmoney_industry ({} days)", days.size());
            return days;
        }

        // 2. derived_industry (fallback)
        var derived = sectorCache.query("derived", "industry", from, to);
        if (derived.size() >= MIN_DAYS) {
            LOG.debug("SectorRSService: using derived_industry ({} days)", derived.size());
            return derived;
        }

        // 3. combined (eastmoney + derived, 去重)
        if (!days.isEmpty() || !derived.isEmpty()) {
            var combined = mergeSectorDays(days, derived);
            // 检查合并后是否有足够多不同日期的数据
            if (combined.size() >= MIN_DAYS) {
                LOG.debug("SectorRSService: using merged eastmoney+derived ({} days)", combined.size());
                return combined;
            }
        }

        // 4. concept as last resort
        if (days.size() < MIN_DAYS) {
            var concept = sectorCache.query("eastmoney", "concept", from, to);
            if (concept.size() >= MIN_DAYS) {
                LOG.debug("SectorRSService: falling back to eastmoney_concept ({} days)", concept.size());
                return concept;
            }
            // 5. derived_concept as last fallback
            var derivedConcept = sectorCache.query("derived", "concept", from, to);
            if (derivedConcept.size() >= MIN_DAYS) {
                LOG.debug("SectorRSService: falling back to derived_concept ({} days)", derivedConcept.size());
                return derivedConcept;
            }
            // 返回 best effort（即使数据不足也尽量用已有数据）
            if (!concept.isEmpty() && concept.size() > derivedConcept.size()) {
                return concept;
            }
            if (!derivedConcept.isEmpty()) return derivedConcept;
        }

        return days;
    }

    /** 合并两个 sector 来源，同名板块的 changePct 取平均。按日期去重，日期冲突时取 days 的。 */
    private static List<SectorDay> mergeSectorDays(List<SectorDay> primary, List<SectorDay> fallback) {
        Map<LocalDate, Map<String, Double>> merged = new LinkedHashMap<>();
        for (var day : primary) {
            Map<String, Double> map = new HashMap<>();
            for (var s : day.sectors()) map.put(s.name(), s.changePct());
            merged.put(day.date(), map);
        }
        for (var day : fallback) {
            if (merged.containsKey(day.date())) continue;
            Map<String, Double> map = new HashMap<>();
            for (var s : day.sectors()) map.put(s.name(), s.changePct());
            merged.put(day.date(), map);
        }
        var result = new ArrayList<SectorDay>();
        for (var e : merged.entrySet()) {
            var sectors = new ArrayList<SectorCache.SectorEntry>();
            for (var se : e.getValue().entrySet()) {
                sectors.add(new SectorCache.SectorEntry(se.getKey(), se.getValue(), 0, ""));
            }
            result.add(new SectorDay(e.getKey(), sectors));
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════════
    // 股票→板块 映射（从 stock_info.jsonl 懒加载）
    // ═══════════════════════════════════════════════════════════════════

    private String getIndustry(String code) {
        ensureStockMaps();
        return stockIndustryCache != null ? stockIndustryCache.get(code) : null;
    }

    private List<String> getConceptTags(String code) {
        ensureStockMaps();
        return stockConceptCache != null ? stockConceptCache.getOrDefault(code, List.of()) : List.of();
    }

    private void ensureStockMaps() {
        if (stockIndustryCache != null) return;
        synchronized (this) {
            if (stockIndustryCache != null) return;
            var industryMap = new HashMap<String, String>();
            var conceptMap = new HashMap<String, List<String>>();
            var infoFile = baseDir.resolve("market/stock_info.jsonl");
            if (Files.exists(infoFile)) {
                try {
                    for (String line : Files.readAllLines(infoFile)) {
                        line = line.strip();
                        if (line.isBlank()) continue;
                        try {
                            var obj = JsonUtils.parseObject(line);
                            if (obj == null) continue;
                            String code = obj.getString("code");
                            if (code == null) continue;

                            String industry = obj.getString("industry");
                            if (industry != null && !industry.isBlank()) {
                                industryMap.put(code, industry);
                            }

                            var arr = obj.getArray("conceptTags");
                            if (arr != null && !arr.isEmpty()) {
                                var tags = new ArrayList<String>();
                                for (int i = 0; i < arr.size(); i++) {
                                    String tag = arr.getString(i);
                                    if (tag != null) tags.add(tag);
                                }
                                conceptMap.put(code, tags);
                            }
                        } catch (Exception ignored) {}
                    }
                    LOG.info("SectorRSService: loaded {} industry/{} concept mappings from stock_info.jsonl",
                        industryMap.size(), conceptMap.size());
                } catch (IOException e) {
                    LOG.warn("SectorRSService: failed to load stock_info.jsonl: {}", e.getMessage());
                }
            }
            stockIndustryCache = industryMap.isEmpty() ? Map.of() : Collections.unmodifiableMap(industryMap);
            stockConceptCache = conceptMap.isEmpty() ? Map.of() : Collections.unmodifiableMap(conceptMap);
        }
    }
}
