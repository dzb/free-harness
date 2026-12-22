package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.analytics.AnalyticsWarmup;
import com.jujin.harness.market.screener.ScoringSignal;
import com.jujin.harness.market.screener.StockScreener;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.KLineStore.CodeBar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 全市场筛选能力（{@code screen_stocks}）。
 *
 * <p><b>本地优先（2026-11-21 实机修复）</b>：此前先拉全市场实时快照
 * （{@code quotes.snapshotBatch(5533)}，恢复期限速下 90 秒都回不来），工具 60s 超时、
 * agent 连续失败放弃。本地 {@code kline_daily} 本来就有全市场日线，MA/连涨/新高/涨幅/量比
 * 都是毫秒级 SQL 计算——所以默认**只算本地、不触网**；只有本地无数据时才走实时快照，
 * 且硬上限 {@value #LIVE_TIMEOUT_MS}ms，绝不把工具拖到 60s。
 *
 * <p>返回只给前 {@code limit} 只（默认 10、上限 20），原始全市场数据绝不进工具返回。
 */
public final class ScreenAbility implements Ability {

    private static final Logger LOG = LoggerFactory.getLogger(ScreenAbility.class);

    /** 实时快照路径的硬上限（本地无数据时才走；超时立刻放弃）。 */
    static final long LIVE_TIMEOUT_MS = 15_000L;
    /** 实时快照缓存时长（同一轮对话多次筛选不重复拉全市场）。 */
    static final long CACHE_TTL_MS = 60_000L;
    /** 本地结果缓存 TTL（本地是收盘数据，不会变；短一点以便新采集后尽快反映）。 */
    static final long LOCAL_CACHE_TTL_MS = 30_000L;
    /** 返回条数上限。 */
    static final int MAX_LIMIT = 20;
    static final int DEFAULT_LIMIT = 10;

    /** 各 criteria 的窗口默认值与上限。 */
    static final int DEFAULT_CONTINUOUS_UP_DAYS = 5;
    static final int MAX_CONTINUOUS_UP_DAYS = 30;
    static final int DEFAULT_NEW_HIGH_DAYS = 60;
    static final int MAX_NEW_HIGH_DAYS = 250;
    static final int DEFAULT_GAIN_DAYS = 20;
    static final int MAX_GAIN_DAYS = 250;
    static final int DEFAULT_VOLUME_DAYS = 5;
    static final int MAX_VOLUME_DAYS = 250;
    static final BigDecimal DEFAULT_VOLUME_RATIO = BigDecimal.valueOf(1.5);

    static final List<String> SUPPORTED = List.of(
        "maGoldenCross", "continuousUp", "newHigh", "gain", "volumeSurge");

    private static final DateTimeFormatter MM_DD = DateTimeFormatter.ofPattern("MM-dd");

    private final QuoteService quotes;
    private final StockScreener screener;
    private final AccountStore accounts;
    private final com.jujin.harness.market.service.StockInfoIndex stockIndex;
    /** 本地数据源（KLineStore 是 final，抽成接口便于单测注入）。 */
    final LocalCloses localCloses;

    /** 本地日线读取口（单测注入假数据）。 */
    interface LocalCloses {
        java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses();
        String latestTradeDate();
        java.util.List<KLineStore.CodeClose> recentCloses(int days);

        /** 最近 N 个交易日的收盘+成交量；默认空 = 该源不支持新信号。 */
        default java.util.List<CodeBar> recentBars(int days) { return java.util.List.of(); }
    }

    /** 筛选条件（days/minPct/maxPct/ratio 的语义随 criteria）。 */
    record Criteria(String name, int days, BigDecimal minPct, BigDecimal maxPct, BigDecimal ratio) {
        String key() {
            return name + "|" + days + "|" + minPct + "|" + maxPct + "|" + ratio;
        }
    }

    /** 缓存：上次筛选信号 + 抓取时间 + 扫描只数 + 数据来源 + 条件键。 */
    private volatile List<ScoringSignal> cachedSignals;
    private volatile int cachedScanned;
    private volatile long cachedAt;
    private volatile String cachedSource = "live";
    private volatile String cachedAsOf;
    private volatile String cachedKey;
    /** 实时快照抓取计数（单测证明本地路径不触网）。 */
    private volatile int snapshotFetches;

    @Inject
    public ScreenAbility(QuoteService quotes,
                         @Inject("maGoldenCross") StockScreener screener,
                         AccountStore accounts,
                         KLineStore klineStore,
                         com.jujin.harness.market.service.StockInfoIndex stockIndex) {
        this.quotes = quotes;
        this.screener = screener;
        this.accounts = accounts;
        this.stockIndex = stockIndex;
        this.localCloses = klineStore == null ? null : new LocalCloses() {
            @Override public java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses() {
                return klineStore.latestTwoCloses(com.jujin.harness.market.Market.CN,
                    KLineStore.Period.DAILY);
            }
            @Override public String latestTradeDate() {
                return klineStore.latestTradeDate(com.jujin.harness.market.Market.CN,
                    KLineStore.Period.DAILY)
                    .map(LocalDate::toString).orElse(null);
            }
            @Override public java.util.List<KLineStore.CodeClose> recentCloses(int days) {
                return klineStore.recentDailyCloses(com.jujin.harness.market.Market.CN,
                    KLineStore.Period.DAILY, days);
            }
            @Override public java.util.List<CodeBar> recentBars(int days) {
                return klineStore.recentDailyBars(com.jujin.harness.market.Market.CN,
                    KLineStore.Period.DAILY, days);
            }
        };
    }

    /** 测试用工厂（注入假本地源；用工厂而非重载构造，避免 null 二义）。 */
    static ScreenAbility withLocalSource(QuoteService quotes, StockScreener screener,
                                         AccountStore accounts, LocalCloses localCloses,
                                         com.jujin.harness.market.service.StockInfoIndex stockIndex) {
        var a = new ScreenAbility(quotes, screener, accounts);
        return a.withLocal(localCloses, stockIndex);
    }

    private ScreenAbility withLocal(LocalCloses closes,
                                    com.jujin.harness.market.service.StockInfoIndex index) {
        return new ScreenAbility(this, closes, index);
    }

    private ScreenAbility(ScreenAbility base, LocalCloses closes,
                          com.jujin.harness.market.service.StockInfoIndex index) {
        this.quotes = base.quotes;
        this.screener = base.screener;
        this.accounts = base.accounts;
        this.localCloses = closes;
        this.stockIndex = index;
    }

    /** 兼容构造（无本地库——单测）。 */
    public ScreenAbility(QuoteService quotes, StockScreener screener, AccountStore accounts) {
        this(quotes, screener, accounts, null, null);
    }

    @Override public String id() { return "screen"; }

    @Override public String title() { return "全市场筛选"; }

    @Override public String whenToUse() {
        return "用户问「哪些票连涨/创新高/涨幅榜/放量/金叉」时做全市场筛选。"
            + "基于本地日线库计算，毫秒级，不依赖实时行情。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("screen_stocks")
            .description("**用户问「哪些票连涨/创新高/涨幅榜/放量/金叉」时用这个**；不要用 get_quote 或新闻搜索拼凑。"
                + "基于**本地日线库**计算（毫秒级、不依赖实时行情、不受行情源限速影响），结果截断为 limit 只。"
                + "支持 criteria："
                + "maGoldenCross（MA5/10/20 金叉，默认）；"
                + "continuousUp（连续 days 个交易日收盘严格上涨且期间无缺失交易日，days 默认 5 上限 30）；"
                + "newHigh（最新收盘 = 最近 days 日最高收盘，days 默认 60 上限 250）；"
                + "gain（days 日累计涨幅落在 [minPct, maxPct]%，days 默认 20）；"
                + "volumeSurge（最新成交量 ≥ days 日均量 × ratio，days 默认 5，ratio 默认 1.5）。"
                + "例：用户问「最近 3 周一直上涨的股票」→ criteria=continuousUp, days=15, limit=10。"
                + "同一轮对话内结果缓存 30 秒。只做技术面筛选；低估值/成长/基本面筛选请用 screen_fundamentals，"
                + "不要用本工具冒充估值筛选。不构成买入建议。")
            .param("criteria", "string", false,
                "maGoldenCross / continuousUp / newHigh / gain / volumeSurge（默认 maGoldenCross）")
            .param("days", "integer", false, "窗口天数：连涨天数 / 新高窗口 / 涨幅窗口 / 均量天数")
            .param("minPct", "number", false, "gain：累计涨幅下限（%，可空）")
            .param("maxPct", "number", false, "gain：累计涨幅上限（%，可空）")
            .param("ratio", "number", false, "volumeSurge：量比阈值（默认 1.5）")
            .param("market", "string", false, "市场（默认 CN）")
            .param("limit", "integer", false, "返回条数（默认 10，上限 20）")
            .readOnly().timeoutMs(20_000)   // 本地毫秒级；实时兜底硬上限 15s，绝不拖到 60s
            .executor(args -> {
                String criteriaName = args != null && args.getString("criteria") != null
                    ? args.getString("criteria").strip() : "maGoldenCross";
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                int limit = DEFAULT_LIMIT;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(MAX_LIMIT, raw));
                var criteria = parseCriteria(criteriaName, args);
                if (criteria == null) return unsupportedMessage(criteriaName);
                return screen(criteria, limit);
            })
            .build());
    }

    /** 条件解析（工具入参版本；未知 criteria → null，调用方给友好提示，不抛异常）。 */
    static Criteria parseCriteria(String name, JsonObject args) {
        return parseCriteria(name,
            args != null ? args.getInt("days") : null,
            args != null ? args.getDouble("minPct") : null,
            args != null ? args.getDouble("maxPct") : null,
            args != null ? args.getDouble("ratio") : null);
    }

    /** 条件解析（原语版本——HTTP 接口与工具共用同一语义）。 */
    static Criteria parseCriteria(String name, Integer rawDays, Double rawMin, Double rawMax,
                                  Double rawRatio) {
        String n = name == null || name.isBlank() ? "maGoldenCross" : name.strip();
        if (!SUPPORTED.contains(n)) return null;
        int days;
        BigDecimal minPct = rawMin != null ? BigDecimal.valueOf(rawMin) : null;
        BigDecimal maxPct = rawMax != null ? BigDecimal.valueOf(rawMax) : null;
        BigDecimal ratio = rawRatio != null ? BigDecimal.valueOf(rawRatio) : DEFAULT_VOLUME_RATIO;
        days = switch (n) {
            case "continuousUp" -> clampDays(rawDays, DEFAULT_CONTINUOUS_UP_DAYS, MAX_CONTINUOUS_UP_DAYS);
            case "newHigh" -> clampDays(rawDays, DEFAULT_NEW_HIGH_DAYS, MAX_NEW_HIGH_DAYS);
            case "gain" -> clampDays(rawDays, DEFAULT_GAIN_DAYS, MAX_GAIN_DAYS);
            case "volumeSurge" -> clampDays(rawDays, DEFAULT_VOLUME_DAYS, MAX_VOLUME_DAYS);
            default -> 0;
        };
        return new Criteria(n, days, minPct, maxPct, ratio);
    }

    private static int clampDays(Integer raw, int def, int max) {
        int d = raw != null ? raw : def;
        return Math.max(1, Math.min(max, d));
    }

    public static String unsupportedMessage(String criteria) {
        return "不支持的 criteria: " + criteria + "（支持：" + String.join(" / ", SUPPORTED)
            + "）。例：连续上涨用 continuousUp + days；创新高用 newHigh；涨幅区间用 gain + minPct/maxPct；"
            + "放量用 volumeSurge + ratio。";
    }

    /** 兼容入口（默认参数）。 */
    String screen(String criteria, int limit) {
        var c = parseCriteria(criteria, null);
        if (c == null) return unsupportedMessage(criteria);
        return screen(c, limit);
    }

    /** 执行筛选：本地优先；本地无数据才走实时快照（硬上限 15s）。 */
    String screen(Criteria c, int limit) {
        LocalScreen local;
        try {
            local = localScreen(c);
        } catch (IllegalStateException e) {
            LOG.warn("[screen] 本地筛选失败: {}", e.getMessage());
            return "筛选失败（本地日线计算）: " + e.getMessage()
                + "。可稍后重试；若持续失败请检查数据库。";
        }
        if (local != null) return render(c.name(), local, limit);

        if (!"maGoldenCross".equals(c.name())) {
            return "本地日线库暂无数据，无法计算 " + c.name() + "（该条件需要日线）。"
                + "请先跑一次数据采集（如 /backfill 或等 15:30 采集），之后筛选为本地计算、毫秒级。";
        }
        LocalScreen live;
        try {
            live = liveScreen();
        } catch (Exception e) {
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            LOG.warn("[screen] 全市场快照失败: {}", why);
            return "筛选失败（全市场快照）: " + why + "；本地日线库也暂无数据，建议先跑一次数据采集。";
        }
        if (live == null) {
            return "本地日线库暂无数据；实时行情快照 " + LIVE_TIMEOUT_MS / 1000
                + " 秒内未返回，已放弃。请先跑一次数据采集（如 /backfill），之后筛选为本地计算、毫秒级。";
        }
        return render(c.name(), live, limit);
    }

    /** HTTP {@code /api/screen} 的 limit 语义：默认 20，钳 1–200（接口专用，工具仍钳 20）。 */
    static final int DEFAULT_HTTP_LIMIT = 20;
    static final int MAX_HTTP_LIMIT = 200;

    /**
     * HTTP {@code /api/screen} 入口（结构化 Map）：与 {@code screen_stocks} 工具**同一套**
     * {@link #parseCriteria} + {@link #localScreen} 本地计算，不另写一份。
     *
     * <p>与工具的唯一差别：**不回落实时快照**——本地没有日线就回 {@code matched:0} + note，
     * 让这条老路彻底不再拉 5533 只全市场快照（实机 90 秒不返回的根因）。
     *
     * @return null = criteria 非法（调用方回 400 + {@link #unsupportedMessage}）
     */
    public Map<String, Object> screenJson(String criteria, Integer days, Double minPct, Double maxPct,
                                          Double ratio, Integer limit) {
        var c = parseCriteria(criteria, days, minPct, maxPct, ratio);
        if (c == null) return null;
        AnalyticsWarmup.request("screen");
        int lim = limit == null ? DEFAULT_HTTP_LIMIT
            : Math.max(1, Math.min(MAX_HTTP_LIMIT, limit));
        LocalScreen r;
        try {
            r = localScreen(c);
        } catch (IllegalStateException e) {
            return emptyResult(c.name(), "本地日线读取/计算失败: " + e.getMessage());
        }
        if (r == null) {
            return emptyResult(c.name(), "本地暂无日线，请先采集（POST /api/data/collect?scope=all"
                + "&force=1，或等 15:30 自动采集）");
        }
        var m = new LinkedHashMap<String, Object>();
        m.put("criteria", c.name());
        m.put("scanned", r.scanned());
        m.put("matched", r.signals().size());
        m.put("cached", r.cached());
        m.put("source", r.source());
        String asOf = r.asOf() == null ? "" : r.asOf();
        m.put("asOf", asOf);
        // HTTP 只走本地（不回落实时快照）→ 有结果就是正常态；无数据那条路在 emptyResult 里
        m.put("degraded", false);
        int n = Math.min(lim, r.signals().size());
        var stocks = new ArrayList<Map<String, Object>>(n);
        for (var sig : r.signals().subList(0, n)) {
            var item = new LinkedHashMap<String, Object>();
            item.put("code", sig.code());
            item.put("signal", sig.screenerName());
            item.put("reason", sig.reason() == null ? "" : sig.reason());
            item.put("score", sig.score());
            stocks.add(item);
        }
        m.put("stocks", stocks);
        m.put("note", "数据源：本地日线（截至 " + asOf + "），不使用实时行情");
        return m;
    }

    /**
     * 本地无数据/计算失败时的空结果（200 + note，不回落实时快照）。
     *
     * <p>{@code degraded=true} 在这里的含义是"没有拿到本地日线"（配合 note 说明），
     * 与有数据时的 {@code degraded=false} 成对——HTTP 路径不存在实时源，故不会再出现
     * "live + 冷却" 那种降级。
     */
    private static Map<String, Object> emptyResult(String criteria, String note) {
        var m = new LinkedHashMap<String, Object>();
        m.put("criteria", criteria);
        m.put("scanned", 0);
        m.put("matched", 0);
        m.put("cached", false);
        m.put("source", "local");
        m.put("asOf", "");
        m.put("degraded", true);
        m.put("stocks", List.of());
        m.put("note", note);
        return m;
    }

    /** 筛选结果（source = local / live）。 */
    record LocalScreen(List<ScoringSignal> signals, int scanned, String asOf, boolean cached,
                       String source) {}

    /**
     * 本地日线筛选（不触网）：读最近 N 个交易日全市场收盘+成交量，按 criteria 计算。
     *
     * @return null = 本地无数据（交给调用方决定是否走实时兜底）
     */
    synchronized LocalScreen localScreen(Criteria c) {
        if (localCloses == null) return null;
        long now = System.currentTimeMillis();
        if (cachedSignals != null && "local".equals(cachedSource) && c.key().equals(cachedKey)
                && now - cachedAt <= LOCAL_CACHE_TTL_MS) {
            return new LocalScreen(cachedSignals, cachedScanned, cachedAsOf, true, "local");
        }
        try {
            int need = neededDays(c);
            var rows = localCloses.recentBars(need);
            if (rows.isEmpty()) {
                // 老接缝（recentBars 未实现）→ 至少还能算金叉
                if ("maGoldenCross".equals(c.name())) {
                    var legacy = localCloses.recentCloses(Math.max(30, need));
                    if (!legacy.isEmpty()) {
                        rows = legacy.stream().map(r -> new CodeBar(r.code(), r.date(), r.close(), 0L))
                            .toList();
                    }
                }
            }
            if (rows.isEmpty()) return null;
            var byCode = groupByCode(rows);
            var marketDates = dropPartialTail(distinctDates(rows), rows, byCode.size());
            var signals = computeSignals(c, byCode, marketDates);
            // asOf 用"已采齐的最后一天"，而不是库内 MAX(date)（那可能是刚采一半的今天）
            String asOf = marketDates.isEmpty() ? localCloses.latestTradeDate()
                : marketDates.get(marketDates.size() - 1).toString();
            cachedSignals = signals;
            cachedScanned = byCode.size();
            cachedAt = System.currentTimeMillis();
            cachedSource = "local";
            cachedAsOf = asOf;
            cachedKey = c.key();
            LOG.info("[screen] 本地日线 {} 只（{}）criteria={} → 命中 {}",
                cachedScanned, asOf, c.name(), signals.size());
            return new LocalScreen(signals, byCode.size(), asOf, false, "local");
        } catch (Exception e) {
            // 读库/计算真失败 ≠ 无数据：必须如实上报，不能被当成"先跑一次采集"
            LOG.warn("[screen] 本地筛选失败: {}", e.getMessage());
            throw new IllegalStateException("本地日线读取/计算失败: " + e.getMessage(), e);
        }
    }

    /** 各 criteria 需要读多少个交易日。 */
    static int neededDays(Criteria c) {
        return switch (c.name()) {
            case "maGoldenCross" -> 30;
            case "continuousUp" -> c.days() + 1;   // 连涨 N 天需要 N+1 个收盘做比较
            case "gain" -> c.days() + 1;           // N 日涨幅 = 最新 / N 个交易日前
            case "volumeSurge" -> c.days() + 1;    // 量比 = 今日量 / 前 N 日均量（不含今日）
            default -> c.days();                   // newHigh
        };
    }

    private static Map<String, TreeMap<LocalDate, CodeBar>> groupByCode(List<CodeBar> rows) {
        var byCode = new LinkedHashMap<String, TreeMap<LocalDate, CodeBar>>();
        for (var r : rows)
            byCode.computeIfAbsent(r.code(), k -> new TreeMap<>()).put(r.date(), r);
        return byCode;
    }

    /**
     * 丢掉"最新交易日只采到一部分"的尾部日期。
     *
     * <p>盘中/补采进行时最新一天可能只有少数代码有数据：若把它算进交易日历，
     * 其余所有票都会判为"缺口"，整轮 matched 恒 0。规则：尾部日期覆盖不足半数代码
     * 就整段裁掉，结果退回到最近一个"采齐"的交易日。
     */
    private static List<LocalDate> dropPartialTail(List<LocalDate> dates, List<CodeBar> rows,
                                                   int codes) {
        if (dates.isEmpty() || codes <= 0) return dates;
        var counts = new java.util.HashMap<LocalDate, Integer>();
        for (var r : rows) counts.merge(r.date(), 1, Integer::sum);
        int i = dates.size() - 1;
        while (i >= 0 && counts.getOrDefault(dates.get(i), 0) * 2 < codes) i--;
        return i == dates.size() - 1 ? dates : new ArrayList<>(dates.subList(0, i + 1));
    }

    private static List<LocalDate> distinctDates(List<CodeBar> rows) {
        var set = new java.util.TreeSet<LocalDate>();
        for (var r : rows) set.add(r.date());
        return new ArrayList<>(set);
    }

    /** 候选（按 criteria 排序后再转 ScoringSignal）。 */
    private record Cand(String code, String signal, BigDecimal score, String reason,
                        LocalDate date, double sortKey) {}

    /**
     * 本地日线 → 各 criteria 的命中（纯函数，可测）。
     *
     * <p>缺口判定用"全市场交易日历"（{@code marketDates}，由本地库 distinct 日期得到）：
     * 连涨/新高/涨幅/量比都要求窗口内每个交易日都有该股数据，缺一天即不命中（停牌/停采）。
     */
    static List<ScoringSignal> computeSignals(Criteria c,
                                              Map<String, TreeMap<LocalDate, CodeBar>> byCode,
                                              List<LocalDate> marketDates) {
        var hits = new ArrayList<Cand>();
        int n = marketDates.size();
        for (var e : byCode.entrySet()) {
            String code = e.getKey();
            var series = e.getValue();
            if ("maGoldenCross".equals(c.name())) {
                var closes = new TreeMap<LocalDate, BigDecimal>();
                series.forEach((d, b) -> closes.put(d, b.close()));
                var cross = detectCross(closes);
                if (cross != null) {
                    hits.add(new Cand(code, "maGoldenCross(本地)", BigDecimal.valueOf(cross.score()),
                        cross.reason(), cross.date(), cross.score()));
                }
                continue;
            }
            int k = switch (c.name()) {
                case "continuousUp", "gain", "volumeSurge" -> c.days() + 1;
                default -> c.days();   // newHigh
            };
            if (k > n) continue;                     // 本地库本身的交易日不足
            var window = marketDates.subList(n - k, n);
            if (!complete(series, window)) continue; // 停牌/缺数据 → 不命中
            var closes = new ArrayList<BigDecimal>(k);
            var volumes = new ArrayList<Long>(k);
            for (var d : window) {
                var bar = series.get(d);
                closes.add(bar.close());
                volumes.add(bar.volume());
            }
            switch (c.name()) {
                case "continuousUp" -> {
                    boolean up = true;
                    for (int i = 1; i < closes.size(); i++)
                        if (closes.get(i).compareTo(closes.get(i - 1)) <= 0) { up = false; break; }
                    if (!up) continue;
                    BigDecimal gain = pctChange(closes.get(0), closes.get(closes.size() - 1));
                    LocalDate from = window.get(0), to = window.get(window.size() - 1);
                    hits.add(new Cand(code, "continuousUp(本地)", BigDecimal.valueOf(c.days()),
                        "连涨 " + c.days() + " 天（" + from.format(MM_DD) + "→" + to.format(MM_DD)
                            + "）" + signedPct(gain),
                        to, gain.doubleValue()));
                }
                case "newHigh" -> {
                    BigDecimal last = closes.get(closes.size() - 1);
                    BigDecimal max = closes.stream().max(BigDecimal::compareTo).orElse(last);
                    if (last.compareTo(max) != 0) continue;   // 差一分都不算新高
                    BigDecimal gain = pctChange(closes.get(0), last);
                    LocalDate to = window.get(window.size() - 1);
                    hits.add(new Cand(code, "newHigh(本地)", gain,
                        c.days() + " 日新高 " + last.toPlainString() + "（" + to.format(MM_DD) + "）",
                        to, gain.doubleValue()));
                }
                case "gain" -> {
                    BigDecimal pct = pctChange(closes.get(0), closes.get(closes.size() - 1));
                    if (c.minPct() != null && pct.compareTo(c.minPct()) < 0) continue;
                    if (c.maxPct() != null && pct.compareTo(c.maxPct()) > 0) continue;
                    LocalDate from = window.get(0), to = window.get(window.size() - 1);
                    hits.add(new Cand(code, "gain(本地)", pct,
                        c.days() + " 日累计 " + signedPct(pct)
                            + "（" + from.format(MM_DD) + "→" + to.format(MM_DD) + "）",
                        to, pct.doubleValue()));
                }
                case "volumeSurge" -> {
                    // 量比 = 今日量 / 前 N 日均量（不含今日，与行情软件的"量比"同口径）
                    long today = volumes.get(volumes.size() - 1);
                    double avg = volumes.subList(0, c.days()).stream()
                        .mapToLong(Long::longValue).average().orElse(0);
                    if (avg <= 0) continue;
                    double r = today / avg;
                    if (BigDecimal.valueOf(r).compareTo(c.ratio()) < 0) continue;
                    LocalDate to = window.get(window.size() - 1);
                    hits.add(new Cand(code, "volumeSurge(本地)",
                        BigDecimal.valueOf(r).setScale(2, RoundingMode.HALF_UP),
                        "量比 " + String.format("%.2f", r) + "（" + c.days() + " 日均量 "
                            + Math.round(avg) + " 手，今日 " + today + " 手）",
                        to, r));
                }
                default -> { }
            }
        }
        hits.sort((a, b) -> switch (c.name()) {
            case "continuousUp" -> {   // 先连涨天数（命中者相同）再涨幅
                int cmp = b.score().compareTo(a.score());
                yield cmp != 0 ? cmp : Double.compare(b.sortKey(), a.sortKey());
            }
            default -> Double.compare(b.sortKey(), a.sortKey());
        });
        var out = new ArrayList<ScoringSignal>(hits.size());
        for (var h : hits) out.add(new ScoringSignal(h.code(), h.signal(), h.score(), h.reason(), h.date()));
        return out;
    }

    private static boolean complete(TreeMap<LocalDate, CodeBar> series, List<LocalDate> window) {
        for (var d : window) if (!series.containsKey(d)) return false;
        return true;
    }

    /** {@code (to/from - 1) * 100}，保留两位（纯函数）。 */
    static BigDecimal pctChange(BigDecimal from, BigDecimal to) {
        if (from == null || to == null || from.signum() == 0) return BigDecimal.ZERO;
        return to.subtract(from).multiply(BigDecimal.valueOf(100))
            .divide(from, 2, RoundingMode.HALF_UP);
    }

    private static String signedPct(BigDecimal pct) {
        return (pct.signum() >= 0 ? "+" : "") + pct.toPlainString() + "%";
    }

    /** 实时快照兜底（硬上限 {@value #LIVE_TIMEOUT_MS}ms）：超时返回 null，不拖住工具。 */
    private synchronized LocalScreen liveScreen() throws Exception {
        long now = System.currentTimeMillis();
        String liveKey = "maGoldenCross|live";
        if (cachedSignals != null && "live".equals(cachedSource) && liveKey.equals(cachedKey)
                && now - cachedAt <= CACHE_TTL_MS) {
            return new LocalScreen(cachedSignals, cachedScanned, cachedAsOf, true, "live");
        }
        var codes = accounts != null ? new ArrayList<>(accounts.universe()) : new ArrayList<String>();
        if (codes.isEmpty()) throw new IllegalStateException(
            "股票 universe 为空（未采集 stock_info 索引）——先跑一次数据采集再筛选");

        var fut = new CompletableFuture<Map<String, StockQuote>>();
        Thread.ofVirtual().name("screen-live").start(() -> {
            try {
                fut.complete(quotes.snapshotBatch(codes));
            } catch (Throwable t) {
                fut.completeExceptionally(t);
            }
        });
        Map<String, StockQuote> snapshot;
        try {
            snapshot = fut.get(LIVE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            snapshotFetches++;
            fut.cancel(true);
            LOG.warn("[screen] 实时快照 {}ms 内未返回，放弃（本地也无数据）", LIVE_TIMEOUT_MS);
            return null;
        }
        snapshotFetches++;
        var quotesList = new ArrayList<StockQuote>(snapshot.values());
        var signals = new ArrayList<>(screener.screen(quotesList));
        signals.sort((a, b) -> b.score().compareTo(a.score()));
        cachedSignals = signals;
        cachedScanned = quotesList.size();
        cachedAt = System.currentTimeMillis();
        cachedSource = "live";
        cachedAsOf = null;
        cachedKey = liveKey;
        LOG.info("[screen] 实时快照 {} 只 → 命中 {}（下次 60s 内复用）", cachedScanned, signals.size());
        return new LocalScreen(signals, quotesList.size(), null, false, "live");
    }

    /** 渲染为工具返回的 JSON 文本（形状与历史一致）。 */
    private String render(String criteria, LocalScreen r, int limit) {
        var sb = new StringBuilder();
        sb.append("{\"criteria\":\"").append(criteria).append("\",\"scanned\":").append(r.scanned())
          .append(",\"matched\":").append(r.signals().size())
          .append(",\"cached\":").append(r.cached())
          .append(",\"source\":\"").append(r.source()).append('"');
        if (r.asOf() != null) sb.append(",\"asOf\":\"").append(r.asOf()).append('"');
        boolean local = "local".equals(r.source());
        // 本地优先是正常路径（不是降级）；实时路径才看限流冷却
        boolean degraded = !local
            && com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent") > 0;
        sb.append(",\"degraded\":").append(degraded);
        sb.append(",\"stocks\":[");
        int n = Math.min(limit, r.signals().size());
        for (int i = 0; i < n; i++) {
            var s = r.signals().get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"code\":\"").append(s.code()).append("\",\"signal\":\"")
              .append(s.screenerName()).append("\",\"reason\":\"")
              .append(escape(s.reason())).append("\",\"score\":").append(s.score()).append('}');
        }
        sb.append(']');
        if (local) {
            // 措辞避开「不可用」：AgentRunner.classifyOutcome 输出含这三字就判工具失败
            sb.append(",\"note\":\"数据源：本地日线（截至 ").append(r.asOf())
              .append("），不使用实时行情\"");
        } else if (degraded) {
            sb.append(",\"degradedReason\":\"实时源限流冷却中（剩余 ")
              .append(com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent") / 1000)
              .append("s）\"");
        }
        sb.append('}');
        return sb.toString();
    }

    /** 本地金叉判据（与 MaGoldenCrossScreener 同口径：前一日 fast≤slow 且当日 fast>slow）。 */
    static Cross detectCross(java.util.NavigableMap<LocalDate, BigDecimal> series) {
        if (series.size() < 21) return null;
        var dates = new ArrayList<>(series.keySet());
        var closes = new ArrayList<>(series.values());
        int n = closes.size();
        double[] ma5 = ma(closes, 5);
        double[] ma10 = ma(closes, 10);
        double[] ma20 = ma(closes, 20);
        int i = n - 1;
        if (crossed(ma5, ma10, i)) {
            return new Cross("MA5↑MA10", 70, "MA5 上穿 MA10", dates.get(i));
        }
        if (crossed(ma5, ma20, i)) {
            return new Cross("MA5↑MA20", 90, "MA5 上穿 MA20", dates.get(i));
        }
        if (crossed(ma10, ma20, i)) {
            return new Cross("MA10↑MA20", 80, "MA10 上穿 MA20", dates.get(i));
        }
        return null;
    }

    private static boolean crossed(double[] fast, double[] slow, int i) {
        return i >= 1 && !Double.isNaN(fast[i]) && !Double.isNaN(slow[i])
            && !Double.isNaN(fast[i - 1]) && !Double.isNaN(slow[i - 1])
            && fast[i - 1] <= slow[i - 1] && fast[i] > slow[i];
    }

    private static double[] ma(List<BigDecimal> closes, int period) {
        int n = closes.size();
        double[] out = new double[n];
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += closes.get(i).doubleValue();
            if (i >= period) sum -= closes.get(i - period).doubleValue();
            out[i] = i >= period - 1 ? sum / period : Double.NaN;
        }
        return out;
    }

    /** 本地判出的单个金叉。 */
    record Cross(String signal, int score, String reason, LocalDate date) {}

    /** 单测/运维观察：全市场实时快照被真正拉了几次（本地路径恒 0）。 */
    int snapshotFetches() { return snapshotFetches; }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 结构化结果（供单测断言形状）。 */
    static Map<String, Object> compact(String criteria, int scanned, List<ScoringSignal> signals,
                                       boolean cached, int limit) {
        var m = new LinkedHashMap<String, Object>();
        m.put("criteria", criteria);
        m.put("scanned", scanned);
        m.put("matched", signals.size());
        m.put("cached", cached);
        var list = new ArrayList<Map<String, Object>>();
        int n = Math.min(Math.min(limit, MAX_LIMIT), signals.size());   // 上限硬钳在形状函数里
        for (var s : signals.subList(0, n)) {
            list.add(Map.of("code", s.code(), "signal", s.screenerName(),
                "score", s.score(), "reason", s.reason() == null ? "" : s.reason()));
        }
        m.put("stocks", list);
        return m;
    }
}
