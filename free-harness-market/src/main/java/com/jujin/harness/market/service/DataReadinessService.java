package com.jujin.harness.market.service;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.collector.DataBackfillService;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.freeway.ioc.annotation.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 数据就绪检查器 — 扫描全量 A 股，评估每只股票各因子的数据准备就绪状态。
 *
 * <p>输出聚合报告，说明各数据类型的覆盖率以及哪些股票存在缺口，
 * 为 {@link DataBackfillService} 提供回填依据。
 *
 * <p>不修改任何数据，纯只读审计。
 */
public final class DataReadinessService {

    private static final Logger LOG = LoggerFactory.getLogger(DataReadinessService.class);

    /** 因子计算需要至少 120 根日 K（MOMENTUM / PRICE52W）。 */
    public static final int MIN_BARS_MOMENTUM = 120;
    /** 因子计算需要至少 20 根日 K（VOLUME / VOL_PRICE_DIV）。 */
    public static final int MIN_BARS_VOLUME = 20;
    /** 因子引擎向后查询 K 线的天数。 */
    public static final int KLINE_LOOKBACK_DAYS = 400;
    /** 基本面出版延迟（天）。 */
    public static final int FUND_PUBLISH_LAG = 90;
    /** 基本面需要至少 2 个年度数据才能做 YoY 增长。 */
    public static final int MIN_FUND_YEARS = 2;
    /** 新闻新鲜度阈值（<b>就绪判定</b>口径——路由决策口径见 DataAvailabilityRouter.NARRATIVE_STALE_DAYS=1，刻意不同勿合并）。 */
    public static final int NEWS_FRESH_DAYS = 7;
    /** K 线新鲜度阈值。 */
    public static final int KLINE_FRESH_DAYS = 3;

    private final StockInfoIndex stockInfoIndex;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final NewsCache newsCache;
    private final FundFlowCache fundFlowCache;
    private final SectorCache sectorCache;

    @Inject
    public DataReadinessService(StockInfoIndex stockInfoIndex,
                                KLineStore klineStore,
                                FundamentalsStore finDataStore,
                                NewsCache newsCache,
                                FundFlowCache fundFlowCache,
                                SectorCache sectorCache) {
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.newsCache = newsCache;
        this.fundFlowCache = fundFlowCache;
        this.sectorCache = sectorCache;
    }

    /**
     * 全量审计：扫描所有 CN 股票，返回就绪报告。
     */
    public ReadinessReport check() {
        return check(com.jujin.harness.market.TimeUtils.nowCn());
    }

    /** 使用指定日期审计，便于回放和确定性测试。 */
    public ReadinessReport check(LocalDate today) {
        stockInfoIndex.ensureLoaded();
        var allCodes = stockInfoIndex.allCnCodes();
        LOG.info("Readiness check starting for {} CN stocks", allCodes.size());

        var summary = new SummaryBuilder(allCodes.size());
        var gaps = new GapListBuilder();

        Path infoFile = Path.of(
            com.jujin.harness.market.DataLayout.cacheDir().resolve("stock_info.jsonl").toString());
        var sectorCodes = loadConceptCodes(infoFile);
        Path sectorDir = infoFile.getParent().resolve("sectors");
        boolean hasSectorSnapshot = hasJsonlFile(sectorDir);
        var latestConcept = sectorCache.latestDate("eastmoney", "concept");
        var latestIndustry = sectorCache.latestDate("eastmoney", "industry");
        var latestSector = latestConcept.isPresent() && latestIndustry.isPresent()
            ? (latestConcept.get().isAfter(latestIndustry.get()) ? latestConcept : latestIndustry)
            : latestConcept.isPresent() ? latestConcept : latestIndustry;
        boolean sectorFresh = latestSector.isPresent()
            && !latestSector.get().isAfter(today)
            && today.toEpochDay() - latestSector.get().toEpochDay() <= KLINE_FRESH_DAYS;

        for (String code : allCodes) {
            boolean klineReady = false;
            boolean klineFresh = false;
            // ── K 线深度检查 ──
            var dailyBars = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                today.minusDays(KLINE_LOOKBACK_DAYS), today);
            if (dailyBars != null && !dailyBars.isEmpty()) {
                summary.klineHasData++;
                int n = dailyBars.size();
                if (n >= MIN_BARS_MOMENTUM) summary.klineEnough120++;
                if (n >= MIN_BARS_VOLUME) summary.klineEnough20++;
                klineReady = n >= MIN_BARS_MOMENTUM;

                // 新鲜度
                LocalDate lastKlineDate = dailyBars.get(dailyBars.size() - 1).date();
                if (lastKlineDate != null) {
                    long staleDays = today.toEpochDay() - lastKlineDate.toEpochDay();
                    if (staleDays >= 0 && staleDays <= KLINE_FRESH_DAYS) {
                        summary.klineFresh++;
                        klineFresh = true;
                    }
                    if (n < MIN_BARS_MOMENTUM) {
                        gaps.insufficientBars.add(code);
                    }
                }
            } else {
                gaps.noKline.add(code);
            }

            // ── 基本面检查 ──
            boolean fundReady = false;
            var fundLines = finDataStore.queryHistory(code, today, FUND_PUBLISH_LAG, 16);
            if (!fundLines.isEmpty()) {
                summary.fundHasData++;
                boolean hasPublishDate = false;
                try {
                    var latest = com.jujin.freeway.commons.json.JsonUtils.parseObject(fundLines.get(0));
                    hasPublishDate = latest.getString("publishDate") != null;
                } catch (Exception ignored) {}
                if (hasPublishDate) summary.fundPublishDateReady++;

                // 检查是否有 ≥2 年的数据覆盖（用于 YoY）
                var years = new HashSet<String>();
                for (String line : fundLines) {
                    try {
                        var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                        String ds = obj.getString("reportDate");
                        if (ds != null && ds.length() >= 4) {
                            years.add(ds.substring(0, 4));
                        }
                    } catch (Exception ignored) {}
                }
                if (years.size() >= MIN_FUND_YEARS) {
                    summary.fundEnoughYoy++;
                }

                // 检查是否有至少 3 期数据（用于 STABILITY）
                if (fundLines.size() >= 3) {
                    summary.fundEnoughStability++;
                }
                fundReady = years.size() >= MIN_FUND_YEARS
                    && fundLines.size() >= 3 && hasPublishDate;
            } else {
                gaps.noFundamentals.add(code);
            }

            // ── 新闻检查 ──
            boolean newsReady = false;
            boolean newsFresh = false;
            var latestNews = newsCache.latestDate(code);
            if (latestNews.isPresent()) {
                summary.newsHasData++;
                newsReady = true;
                long staleDays = today.toEpochDay() - latestNews.get().toEpochDay();
                if (staleDays >= 0 && staleDays <= NEWS_FRESH_DAYS) {
                    summary.newsFresh++;
                    newsFresh = true;
                }
            } else {
                gaps.noNews.add(code);
            }

            // ── 资金流检查 ──
            boolean flowReady = false;
            boolean flowFresh = false;
            var latestFlow = fundFlowCache.latestDate(code);
            if (latestFlow.isPresent()) {
                summary.flowHasData++;
                flowReady = true;
                long staleDays = today.toEpochDay() - latestFlow.get().toEpochDay();
                if (staleDays >= 0 && staleDays <= NEWS_FRESH_DAYS) {
                    summary.flowFresh++;
                    flowFresh = true;
                }
            } else {
                gaps.noFundFlow.add(code);
            }

            // ── 板块/概念标签 ──
            boolean sectorReady = hasSectorSnapshot && sectorCodes.contains(code);
            if (sectorReady) summary.sectorHeatReady++;

            // “全量就绪”按因子核心输入逐只交叉统计，不能用各缺口数量相减，
            // 因为同一只股票可能同时出现在多个缺口集合中。
            if (klineReady && fundReady && newsReady && flowReady && sectorReady) {
                summary.allFiveReady++;
            }
            if (klineFresh && newsFresh && flowFresh && sectorFresh) {
                summary.allFiveFresh++;
            }
        }

        // 板块快照检查
        summary.sectorSnapshots = new HashMap<>();
        var snapshotDir = com.jujin.harness.market.DataLayout.cacheDir().resolve("sectors");
        if (Files.exists(snapshotDir)) {
            try {
                var files = snapshotDir.toFile().listFiles((d, n) -> n.endsWith(".jsonl"));
                if (files != null) {
                    for (var f : files) {
                        try (var lines = Files.lines(f.toPath())) {
                            long count = lines.count();
                            summary.sectorSnapshots.put(f.getName(), (int) count);
                        }
                    }
                }
            } catch (Exception e) {
                LOG.warn("Failed to read sector dir: {}", e.getMessage());
            }
        }

        LOG.info("Readiness check done: {} stocks, fund={}, flow={}, news={}, kline≥120={}",
            allCodes.size(), summary.fundHasData, summary.flowHasData,
            summary.newsHasData, summary.klineEnough120);

        return new ReadinessReport(summary.build(), gaps.build(), today);
    }

    private static Set<String> loadConceptCodes(Path infoFile) {
        if (!Files.exists(infoFile)) return Set.of();
        var codes = new HashSet<String>();
        try (var lines = Files.lines(infoFile)) {
            lines.forEach(line -> {
                try {
                    var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                    String code = obj.getString("code");
                    var tags = obj.getArray("conceptTags");
                    if (code != null && tags != null && !tags.isEmpty()) codes.add(code);
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        return codes;
    }

    private static boolean hasJsonlFile(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (var files = Files.list(dir)) {
            return files.anyMatch(p -> p.getFileName().toString().endsWith(".jsonl"));
        } catch (Exception e) {
            return false;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 就绪报告 — 序列化为 JSON。 */
    public record ReadinessReport(
        Summary summary,
        GapList gaps,
        LocalDate checkDate
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("checkDate", checkDate.toString());
            m.put("summary", summary.toJson());
            m.put("gaps", gaps.toJson());
            return m;
        }
    }

    /** 聚合统计。 */
    public record Summary(
        int totalStocks,
        int klineHasData,
        int klineEnough120,
        int klineEnough20,
        int klineFresh,
        int fundHasData,
        int fundPublishDateReady,
        int fundEnoughYoy,
        int fundEnoughStability,
        int newsHasData,
        int newsFresh,
        int flowHasData,
        int flowFresh,
        int sectorHeatReady,
        int allFiveReady,
        int allFiveFresh,
        Map<String, Integer> sectorSnapshots
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("totalStocks", totalStocks);
            m.put("klineHasData", klineHasData);
            m.put("klineEnough120", klineEnough120);
            m.put("klineEnough20", klineEnough20);
            m.put("klineFresh", klineFresh);
            m.put("fundHasData", fundHasData);
            m.put("fundPublishDateReady", fundPublishDateReady);
            m.put("fundEnoughYoy", fundEnoughYoy);
            m.put("fundEnoughStability", fundEnoughStability);
            m.put("newsHasData", newsHasData);
            m.put("newsFresh", newsFresh);
            m.put("flowHasData", flowHasData);
            m.put("flowFresh", flowFresh);
            m.put("sectorHeatReady", sectorHeatReady);
            m.put("allFiveReady", allFiveReady);
            m.put("allFiveFresh", allFiveFresh);
            m.put("sectorSnapshots", sectorSnapshots);
            // 补充百分比
            if (totalStocks > 0) {
                m.put("coverage", Map.of(
                    "kline", Math.round(1000.0 * klineHasData / totalStocks) / 10.0,
                    "klineEnough120", Math.round(1000.0 * klineEnough120 / totalStocks) / 10.0,
                    "fundamentals", Math.round(1000.0 * fundHasData / totalStocks) / 10.0,
                    "fundPublishDate", Math.round(1000.0 * fundPublishDateReady / totalStocks) / 10.0,
                    "news", Math.round(1000.0 * newsHasData / totalStocks) / 10.0,
                    "fundFlow", Math.round(1000.0 * flowHasData / totalStocks) / 10.0
                ));
            }
            return m;
        }
    }

    private static class SummaryBuilder {
        int totalStocks;
        int klineHasData, klineEnough120, klineEnough20, klineFresh;
        int fundHasData, fundPublishDateReady, fundEnoughYoy, fundEnoughStability;
        int newsHasData, newsFresh;
        int flowHasData, flowFresh;
        int sectorHeatReady;
        int allFiveReady, allFiveFresh;
        Map<String, Integer> sectorSnapshots = new HashMap<>();

        SummaryBuilder(int total) { this.totalStocks = total; }

        Summary build() {
            return new Summary(totalStocks, klineHasData, klineEnough120, klineEnough20,
                klineFresh, fundHasData, fundPublishDateReady, fundEnoughYoy, fundEnoughStability,
                newsHasData, newsFresh, flowHasData, flowFresh,
                sectorHeatReady, allFiveReady, allFiveFresh, sectorSnapshots);
        }
    }

    /** 缺口列表 — 只记录有问题的股票，非缺口期留空。 */
    public record GapList(
        List<String> noKline,
        List<String> insufficientBars,
        List<String> noFundamentals,
        List<String> noNews,
        List<String> noFundFlow
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            if (!noKline.isEmpty()) m.put("noKline", limitList(noKline));
            if (!insufficientBars.isEmpty()) m.put("insufficientBars", limitList(insufficientBars));
            if (!noFundamentals.isEmpty()) m.put("noFundamentals", limitList(noFundamentals));
            if (!noNews.isEmpty()) m.put("noNews", limitList(noNews));
            if (!noFundFlow.isEmpty()) m.put("noFundFlow", limitList(noFundFlow));
            m.put("gapCounts", Map.of(
                "noKline", noKline.size(),
                "insufficientBars", insufficientBars.size(),
                "noFundamentals", noFundamentals.size(),
                "noNews", noNews.size(),
                "noFundFlow", noFundFlow.size()
            ));
            return m;
        }

        private static List<String> limitList(List<String> list) {
            if (list.size() <= 20) return list;
            var head = new ArrayList<>(list.subList(0, 20));
            head.add("… (" + (list.size() - 20) + " more)");
            return head;
        }
    }

    private static class GapListBuilder {
        final List<String> noKline = new ArrayList<>();
        final List<String> insufficientBars = new ArrayList<>();
        final List<String> noFundamentals = new ArrayList<>();
        final List<String> noNews = new ArrayList<>();
        final List<String> noFundFlow = new ArrayList<>();

        GapList build() {
            return new GapList(noKline, insufficientBars, noFundamentals, noNews, noFundFlow);
        }
    }
}
