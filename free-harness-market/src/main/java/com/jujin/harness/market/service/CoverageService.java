package com.jujin.harness.market.service;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 数据覆盖与缺口报告（{@code GET /api/data/coverage} 与 agent 工具 {@code market_coverage}
 * 的共同真源）。
 *
 * <p><b>口径</b>
 * <ul>
 *   <li><b>日线</b>：只读覆盖账本 {@code data_coverage}（一行一码：first/last/bars），
 *       用交易日历推算应有根数与实际 bars 比对；差 &gt; {@code max(5, 1%)} 判缺口。
 *       全市场聚合只报「疑似缺口：应有 N 根，实有 M 根」，不逐股扫明细。</li>
 *   <li><b>基本面</b>：按连续季报判定——应有季数 vs 实际不同 reportDate 数，缺季即缺口。</li>
 *   <li><b>新闻/资金流/公告</b>：源端是滚动窗口，只报「实际能到 XXXX-XX」，绝不假装成功。</li>
 * </ul>
 *
 * <p><b>体积</b>：缺口清单只给前 {@value #MAX_GAP_ENTRIES} 条 + 总数（参考 {@code /api/boot/status}
 * 的精简做法）；单码查询才给逐段明细。
 */
public final class CoverageService {

    private static final Logger LOG = LoggerFactory.getLogger(CoverageService.class);

    /** 缺口清单输出上限（全市场聚合时）。 */
    public static final int MAX_GAP_ENTRIES = 20;
    /** 缓存目录扫描上限（新闻/资金流/公告是文件缓存，逐文件读日期）。 */
    public static final int MAX_CACHE_FILES = 500;
    /**
     * 缺口判定：绝对阈值与相对阈值取大者。
     *
     * <p>2026-11-19 调宽到 {@code max(20, 5%)}：停牌、上市首日、退市前的不完整区间属正常，
     * 原来的 {@code max(5, 1%)} 会把大批正常股票报成缺口（5533 只里几百条噪音）。
     */
    static final int GAP_MIN_DIFF = 20;
    static final double GAP_RATIO = 0.05;

    private final KLineStore klineStore;
    private final FundamentalsStore fundamentals;
    private final NewsCache newsCache;
    private final FundFlowCache fundFlowCache;
    private final AnnouncementsCache announcementsCache;
    private final StockInfoIndexHolder universe;

    /** 懒取 universe 大小（避免硬依赖 StockInfoIndex 的加载时机）。 */
    public interface StockInfoIndexHolder { int size(); }

    @Inject
    public CoverageService(KLineStore klineStore, FundamentalsStore fundamentals,
                           NewsCache newsCache, FundFlowCache fundFlowCache,
                           AnnouncementsCache announcementsCache,
                           com.jujin.harness.market.service.StockInfoIndex index) {
        this(klineStore, fundamentals, newsCache, fundFlowCache, announcementsCache,
            index != null ? index::size : () -> 0);
    }

    public CoverageService(KLineStore klineStore, FundamentalsStore fundamentals,
                           NewsCache newsCache, FundFlowCache fundFlowCache,
                           AnnouncementsCache announcementsCache, StockInfoIndexHolder universe) {
        this.klineStore = klineStore;
        this.fundamentals = fundamentals;
        this.newsCache = newsCache;
        this.fundFlowCache = fundFlowCache;
        this.announcementsCache = announcementsCache;
        this.universe = universe;
    }

    // ── 纯逻辑（可测） ───────────────────────────────────────

    /** 缺口判定：差额 &gt; max(20, 5% 应有根数)。 */
    static boolean isGap(int expected, int actual) {
        int diff = expected - actual;
        if (diff <= 0) return false;
        return diff > Math.max(GAP_MIN_DIFF, (int) Math.floor(expected * GAP_RATIO));
    }

    /** 实有/应有（保留 3 位小数），便于人判断缺口严重程度。 */
    static double ratio(int expected, int actual) {
        if (expected <= 0) return 1.0;
        return Math.round(Math.min(1.0, (double) actual / expected) * 1000.0) / 1000.0;
    }

    /**
     * 逐段定位缺口：在 {@code [from,to]} 内按交易日历枚举应有交易日，减去实际存在集合，
     * 返回连续缺失段（相邻交易日合并成一段）。
     */
    static List<Map<String, Object>> missingSegments(List<LocalDate> present, LocalDate from,
                                                     LocalDate to, Predicate<LocalDate> trading) {
        var have = new HashMap<LocalDate, Boolean>();
        for (LocalDate d : present) have.put(d, Boolean.TRUE);
        var out = new ArrayList<Map<String, Object>>();
        LocalDate segStart = null;
        LocalDate segEnd = null;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!trading.test(d)) continue;
            if (have.containsKey(d)) {
                if (segStart != null) { out.add(segment(segStart, segEnd)); segStart = null; }
            } else {
                if (segStart == null) segStart = d;
                segEnd = d;
            }
        }
        if (segStart != null) out.add(segment(segStart, segEnd));
        return out;
    }

    private static Map<String, Object> segment(LocalDate from, LocalDate to) {
        var m = new LinkedHashMap<String, Object>();
        m.put("from", from.toString());
        m.put("to", to.toString());
        return m;
    }

    /** 交易日前缀和：{@code expected(from,to)} 变成 O(1)，避免 5500 码 × 2500 天逐日判定。 */
    static final class TradingDayPrefix {
        private final LocalDate base;
        private final int[] prefix;   // prefix[i] = [base, base+i] 内的交易日数

        TradingDayPrefix(LocalDate base, LocalDate max, Predicate<LocalDate> trading) {
            this.base = base;
            int n = (int) (max.toEpochDay() - base.toEpochDay()) + 1;
            this.prefix = new int[Math.max(n, 1)];
            int acc = 0;
            for (int i = 0; i < prefix.length; i++) {
                if (trading.test(base.plusDays(i))) acc++;
                prefix[i] = acc;
            }
        }

        int count(LocalDate from, LocalDate to) {
            if (from == null || to == null || to.isBefore(from)) return 0;
            int hi = (int) (to.toEpochDay() - base.toEpochDay());
            int lo = (int) (from.toEpochDay() - base.toEpochDay());
            if (hi < 0 || lo >= prefix.length) return 0;
            hi = Math.min(hi, prefix.length - 1);
            int before = lo <= 0 ? 0 : prefix[lo - 1];
            return prefix[hi] - before;
        }
    }

    // ── 报告 ────────────────────────────────────────────────

    /** 全市场聚合（或单码）报告。 */
    public Map<String, Object> report(String marketName, String code) {
        // 当前只有 CN 一个市场（Market 枚举单值）；参数保留是为了 API 形状稳定
        Market m = Market.CN;

        var root = new LinkedHashMap<String, Object>();
        root.put("market", m.name());
        if (code != null && !code.isBlank()) {
            root.put("code", code);
            root.put("kline", klineCode(m, code));
            root.put("fundamentals", fundamentalsCode(code));
            root.put("news", cacheCode("news", newsCache != null ? newsCache.earliestDate(code) : Optional.empty(),
                newsCache != null ? newsCache.latestDate(code) : Optional.empty(),
                newsCache != null ? newsCache.count(code) : 0));
            root.put("fundflow", cacheCode("fundflow",
                fundFlowCache != null ? fundFlowCache.earliestDate(code) : Optional.empty(),
                fundFlowCache != null ? fundFlowCache.latestDate(code) : Optional.empty(),
                fundFlowCache != null ? fundFlowCache.count(code) : 0));
            root.put("announcements", cacheCode("announcements",
                announcementsCache != null ? announcementsCache.earliestDate(code) : Optional.empty(),
                announcementsCache != null ? announcementsCache.latestDate(code) : Optional.empty(),
                // 公告缓存没有 count()：用已有条数近似=当日查询结果大小，取不到就是 0
                // （业务日期必须走 TimeUtils.nowCn()——非 CN 主机上取本机日期会差一天）
                announcementsCache != null
                    ? announcementsCache.query(code,
                        com.jujin.harness.market.TimeUtils.nowCn()).size() : 0));
            return root;
        }

        root.put("universe", universe != null ? universe.size() : 0);
        root.put("kline", klineMarket(m));
        root.put("fundamentals", fundamentalsMarket());
        root.put("news", cacheMarket("news", newsDir(newsCache)));
        root.put("fundflow", cacheMarket("fundflow", newsDir(fundFlowCache)));
        root.put("announcements", cacheMarket("announcements", newsDir(announcementsCache)));
        return root;
    }

    // ── 日线 ────────────────────────────────────────────────

    private Map<String, Object> klineMarket(Market market) {
        var rows = klineStore != null
            ? klineStore.coverageRows(market, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE)
            : List.<KLineStore.CoverageRow>of();
        var out = new LinkedHashMap<String, Object>();
        if (rows.isEmpty()) {
            out.put("earliest", null);
            out.put("latest", null);
            out.put("covered", 0);
            out.put("total", universe != null ? universe.size() : 0);
            var g = gaps(0, List.of(), false);
            g.put("scope", "internal");
            g.put("kinds", kinds(0, 0, 0));
            out.put("gaps", g);
            return out;
        }

        LocalDate min = null, max = null;
        for (var r : rows) {
            if (r.firstDate() != null && (min == null || r.firstDate().isBefore(min))) min = r.firstDate();
            if (r.lastDate() != null && (max == null || r.lastDate().isAfter(max))) max = r.lastDate();
        }
        var prefix = new TradingDayPrefix(min, max, d -> TradingCalendar.isTradingDay(d, market));

        int suspects = 0;
        int lateStart = 0;
        int withoutLatest = 0;
        var entries = new ArrayList<Map<String, Object>>();
        var suspectCodes = new ArrayList<String>();
        for (var r : rows) {
            if (r.firstDate() != null && min != null && r.firstDate().isAfter(min)) lateStart++;
            if (r.lastDate() != null && max != null && r.lastDate().isBefore(max)) withoutLatest++;
            int expected = prefix.count(r.firstDate(), r.lastDate());
            if (!isGap(expected, r.bars())) continue;
            suspects++;
            if (entries.size() < MAX_GAP_ENTRIES) {
                suspectCodes.add(r.code());
                var e = new LinkedHashMap<String, Object>();
                e.put("code", r.code());
                e.put("expected", expected);
                e.put("actual", r.bars());
                e.put("ratio", ratio(expected, r.bars()));
                e.put("note", "疑似缺口：应有 " + expected + " 根，实有 " + r.bars() + " 根");
                entries.add(e);
            }
        }
        out.put("earliest", min != null ? min.toString() : null);
        out.put("latest", max != null ? max.toString() : null);
        out.put("covered", rows.size());
        out.put("total", universe != null ? universe.size() : rows.size());
        out.put("lateStart", lateStart);
        out.put("withoutLatestBar", withoutLatest);
        var g = gaps(suspects, entries, suspects > entries.size());
        g.put("codes", suspectCodes);   // 仅前 MAX_GAP_ENTRIES 个，总数看 total
        g.put("scope", "internal");     // 只统计本地首末之间；上市前/退市后未计入
        g.put("kinds", kinds(suspects, lateStart, withoutLatest));
        out.put("gaps", g);
        return out;
    }

    private Map<String, Object> klineCode(Market market, String code) {
        var out = new LinkedHashMap<String, Object>();
        var row = klineStore != null
            ? klineStore.coverageRows(market, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE).stream()
                .filter(r -> code.equals(r.code())).findFirst().orElse(null)
            : null;
        if (row == null) {
            out.put("earliest", null);
            out.put("latest", null);
            out.put("covered", 0);
            out.put("total", 1);
            out.put("gaps", gaps(1, List.of(Map.of("code", code, "note", "账本无此码")), false));
            return out;
        }
        var prefix = new TradingDayPrefix(row.firstDate(), row.lastDate(),
            d -> TradingCalendar.isTradingDay(d, market));
        int expected = prefix.count(row.firstDate(), row.lastDate());

        // 单码才做明细扫描（逐段定位）——全市场聚合绝不这么干
        var segments = new ArrayList<Map<String, Object>>();
        if (isGap(expected, row.bars()) && klineStore != null) {
            var dates = new ArrayList<LocalDate>();
            for (var b : klineStore.query(code, market, KLineStore.Period.DAILY,
                    row.firstDate(), row.lastDate())) {
                dates.add(b.date());
            }
            segments.addAll(missingSegments(dates, row.firstDate(), row.lastDate(),
                d -> TradingCalendar.isTradingDay(d, market)));
        }
        out.put("earliest", row.firstDate() != null ? row.firstDate().toString() : null);
        out.put("latest", row.lastDate() != null ? row.lastDate().toString() : null);
        out.put("covered", 1);
        out.put("total", 1);
        out.put("expected", expected);
        out.put("actual", row.bars());
        out.put("ratio", ratio(expected, row.bars()));
        // total = 缺口段数（单码口径；全市场才是"疑似缺口的代码数"）
        boolean gap = isGap(expected, row.bars());
        var g = gaps(gap ? segments.size() : 0, segments, false);
        g.put("codes", gap ? List.of(code) : List.of());
        out.put("gaps", g);
        return out;
    }

    private static Map<String, Object> kinds(int internal, int lateStart, int withoutLatest) {
        var m = new LinkedHashMap<String, Object>();
        m.put("internal", internal);
        m.put("lateStart", lateStart);
        m.put("withoutLatestBar", withoutLatest);
        return m;
    }

    private static Map<String, Object> gaps(int total, List<Map<String, Object>> entries,
                                            boolean truncated) {
        var g = new LinkedHashMap<String, Object>();
        g.put("total", total);
        g.put("segments", entries);
        if (truncated) g.put("truncated", true);
        return g;
    }

    // ── 基本面 ──────────────────────────────────────────────

    private Map<String, Object> fundamentalsMarket() {
        var out = new LinkedHashMap<String, Object>();
        var rows = fundamentals != null ? fundamentals.coverageRows() : List.<FundamentalsStore.CoverageRow>of();
        int total = universe != null ? universe.size() : rows.size();
        if (rows.isEmpty()) {
            out.put("earliest", null);
            out.put("latest", null);
            out.put("covered", 0);
            out.put("total", total);
            out.putAll(latestReportStats(rows));
            out.put("latestReportTotal", total);
            out.put("latestReportRatio", coveredRatio(total, 0));
            out.put("staleLatestReport", total);
            var g0 = gaps(0, List.of(), false);
            g0.put("kinds", Map.of("missingQuarter", 0, "staleLatestReport", total));
            out.put("gaps", g0);
            return out;
        }
        LocalDate min = null, max = null;
        int missingQuarters = 0;
        int preListingCodes = 0;
        var entries = new ArrayList<Map<String, Object>>();
        var firstTrades = firstTradeDates();
        for (var r : rows) {
            if (r.firstDate() != null && (min == null || r.firstDate().isBefore(min))) min = r.firstDate();
            if (r.lastDate() != null && (max == null || r.lastDate().isAfter(max))) max = r.lastDate();
            LocalDate effectiveFirst = effectiveFirstReport(r, firstTrades);
            if (effectiveFirst != null && r.firstDate() != null
                    && effectiveFirst.isAfter(r.firstDate())) preListingCodes++;
            int expected = quartersBetween(effectiveFirst, r.lastDate());
            if (r.quarters() < expected) {
                missingQuarters++;
                if (entries.size() < MAX_GAP_ENTRIES) {
                    var e = new LinkedHashMap<String, Object>();
                    e.put("code", r.code());
                    e.put("expectedQuarters", expected);
                    e.put("actualQuarters", r.quarters());
                    e.put("note", "缺季：" + (expected - r.quarters()) + " 个季度");
                    entries.add(e);
                }
            }
        }
        out.put("earliest", min != null ? min.toString() : null);
        out.put("latest", max != null ? max.toString() : null);
        out.put("covered", rows.size());
        out.put("total", total);
        var latest = latestReportStats(rows);
        out.putAll(latest);
        int latestCovered = ((Number) latest.get("latestReportCovered")).intValue();
        out.put("latestReportTotal", total);
        out.put("latestReportRatio", coveredRatio(total, latestCovered));
        out.put("preListingCodes", preListingCodes);
        int staleLatest = Math.max(0, total - latestCovered);
        out.put("staleLatestReport", staleLatest);
        var g = gaps(missingQuarters, entries, missingQuarters > entries.size());
        g.put("kinds", Map.of("missingQuarter", missingQuarters,
            "staleLatestReport", staleLatest));
        out.put("gaps", g);
        return out;
    }

    /** 最新报告期覆盖率：无宇宙/无数据时返回 0，不能用 ratio(0,0)=1 冒充全覆盖。 */
    static double coveredRatio(int total, int covered) {
        if (total <= 0) return 0.0;
        return Math.round(Math.min(1.0, (double) covered / total) * 1000.0) / 1000.0;
    }

    /** 日线首笔交易日映射（财报覆盖以上市后应披露季度为准）。 */
    private Map<String, LocalDate> firstTradeDates() {
        var out = new LinkedHashMap<String, LocalDate>();
        if (klineStore == null) return out;
        try {
            for (var r : klineStore.coverageRows(Market.CN,
                    KLineStore.Period.DAILY, KLineStore.ADJUST_NONE)) {
                if (r.code() != null && r.firstDate() != null) out.put(r.code(), r.firstDate());
            }
        } catch (Exception e) {
            LOG.debug("CoverageService firstTradeDates failed: {}", e.getMessage());
        }
        return out;
    }

    static LocalDate effectiveFirstReport(FundamentalsStore.CoverageRow row,
                                          Map<String, LocalDate> firstTrades) {
        if (row == null) return null;
        LocalDate first = row.firstDate();
        LocalDate listed = firstTrades != null ? firstTrades.get(row.code()) : null;
        return listed != null && (first == null || listed.isAfter(first)) ? listed : first;
    }

    /** 最新报告期的覆盖：latest 可能只有少数公司已披露，必须单独给出只数。 */
    static Map<String, Object> latestReportStats(
            List<FundamentalsStore.CoverageRow> rows) {
        LocalDate latest = null;
        int covered = 0;
        for (var r : rows) {
            if (r.lastDate() == null) continue;
            if (latest == null || r.lastDate().isAfter(latest)) {
                latest = r.lastDate();
                covered = 1;
            } else if (r.lastDate().equals(latest)) {
                covered++;
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("latestReport", latest != null ? latest.toString() : null);
        out.put("latestReportCovered", covered);
        return out;
    }

    private Map<String, Object> fundamentalsCode(String code) {
        var out = new LinkedHashMap<String, Object>();
        var row = fundamentals != null
            ? fundamentals.coverageRows().stream().filter(r -> code.equals(r.code())).findFirst().orElse(null)
            : null;
        if (row == null) {
            out.put("earliest", null);
            out.put("latest", null);
            out.put("covered", 0);
            out.put("total", 1);
            out.put("gaps", gaps(1, List.of(Map.of("code", code, "note", "无季报数据")), false));
            return out;
        }
        LocalDate effectiveFirst = effectiveFirstReport(row, firstTradeDates());
        int expected = quartersBetween(effectiveFirst, row.lastDate());
        var entries = new ArrayList<Map<String, Object>>();
        if (row.quarters() < expected && fundamentals != null) {
            var have = fundamentals.quarterEnds(code);
            LocalDate q = lastQuarterEndBefore(effectiveFirst);
            while (q != null && !q.isAfter(row.lastDate())) {
                if (!have.contains(q)) {
                    var e = new LinkedHashMap<String, Object>();
                    e.put("quarter", q.toString());
                    entries.add(e);
                }
                q = q.plusMonths(3);
            }
        }
        out.put("earliest", row.firstDate() != null ? row.firstDate().toString() : null);
        out.put("latest", row.lastDate() != null ? row.lastDate().toString() : null);
        out.put("covered", 1);
        out.put("total", 1);
        out.put("expectedQuarters", expected);
        out.put("actualQuarters", row.quarters());
        out.put("gaps", gaps(row.quarters() < expected ? entries.size() : 0, entries, false));
        return out;
    }

    /** 首尾之间应有的季度数（含两端）。 */
    static int quartersBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) return 0;
        return (int) (java.time.temporal.ChronoUnit.MONTHS.between(
            from.withDayOfMonth(1), to.withDayOfMonth(1)) / 3) + 1;
    }

    private static LocalDate lastQuarterEndBefore(LocalDate date) {
        int month = date.getMonthValue();
        int q = ((month - 1) / 3) + 1;
        return LocalDate.of(date.getYear(), q * 3, 1).minusDays(1);
    }

    // ── 缓存类（新闻/资金流/公告） ────────────────────────────

    private static Map<String, Object> cacheCode(String topic, Optional<LocalDate> earliest,
                                                 Optional<LocalDate> latest, long count) {
        var out = new LinkedHashMap<String, Object>();
        out.put("earliest", earliest.map(LocalDate::toString).orElse(null));
        out.put("latest", latest.map(LocalDate::toString).orElse(null));
        out.put("count", count);
        out.put("note", "源端滚动窗口，" + (latest.isPresent()
            ? "实际能到 " + latest.get() : "暂无数据"));
        return out;
    }

    private static Path newsDir(Object cache) {
        if (cache instanceof NewsCache c) return c.directory();
        if (cache instanceof FundFlowCache c) return c.directory();
        if (cache instanceof AnnouncementsCache c) return c.directory();
        return null;
    }

    /**
     * 缓存目录聚合：文件数 + 抽样日期范围。上限 {@value #MAX_CACHE_FILES} 个文件，
     * 超出即 {@code truncated:true} —— 如实标注「抽样」，不假装扫全量。
     */
    Map<String, Object> cacheMarket(String topic, Path dir) {
        var out = new LinkedHashMap<String, Object>();
        if (dir == null || !Files.isDirectory(dir)) {
            out.put("earliest", null);
            out.put("latest", null);
            out.put("codes", 0);
            out.put("note", "缓存目录不存在（源端滚动窗口，暂无数据）");
            return out;
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                if (Files.isDirectory(p)) {
                    // 分片布局（256 桶）：下钻一层取 *.jsonl，不做深层递归
                    try (Stream<Path> inner = Files.list(p)) {
                        inner.filter(f -> f.getFileName().toString().endsWith(".jsonl"))
                            .forEach(files::add);
                    } catch (Exception ignore) {
                        // 单个桶不可读不影响整体
                    }
                } else if (p.getFileName().toString().endsWith(".jsonl")) {
                    files.add(p);
                }
            }
        } catch (Exception e) {
            out.put("codes", 0);
            out.put("note", "缓存目录不可读: " + e.getMessage());
            return out;
        }
        LocalDate min = null, max = null;
        int scanned = 0;
        for (Path f : files) {
            if (scanned >= MAX_CACHE_FILES) break;
            scanned++;
            try {
                String text = Files.readString(f);
                Matcher m = DATE_FIELD.matcher(text);
                while (m.find()) {
                    LocalDate d;
                    try { d = LocalDate.parse(m.group(1)); } catch (Exception ignore) { continue; }
                    if (min == null || d.isBefore(min)) min = d;
                    if (max == null || d.isAfter(max)) max = d;
                }
            } catch (Exception ignore) {
                // 单个缓存文件坏掉不影响整体报告
            }
        }
        out.put("earliest", min != null ? min.toString() : null);
        out.put("latest", max != null ? max.toString() : null);
        out.put("codes", files.size());
        out.put("scanned", scanned);
        if (files.size() > scanned) out.put("truncated", true);
        out.put("note", "源端滚动窗口，" + (max != null ? "实际能到 " + max : "暂无数据")
            + (files.size() > scanned ? "（抽样 " + scanned + "/" + files.size() + " 个文件）" : ""));
        return out;
    }

    private static final Pattern DATE_FIELD =
        Pattern.compile("\"(?:date|tradeDate|reportDate)\"\\s*:\\s*\"(\\d{4}-\\d{2}-\\d{2})");

    /** 单码摘要（agent 工具 data_status 补「最早日 + 缺口」用）。 */
    public Map<String, Object> describe(String code) {
        try {
            var r = report("CN", code);
            var out = new LinkedHashMap<String, Object>();
            out.put("kline", r.get("kline"));
            out.put("fundamentals", r.get("fundamentals"));
            return out;
        } catch (Exception e) {
            LOG.warn("[coverage] describe %s failed: %s", code, e.getMessage());
            return Map.of();
        }
    }
}
