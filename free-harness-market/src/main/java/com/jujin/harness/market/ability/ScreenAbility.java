package com.jujin.harness.market.ability;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.screener.ScoringSignal;
import com.jujin.harness.market.screener.StockScreener;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全市场筛选能力（{@code screen_stocks}）。
 *
 * <p>此前 {@code /api/screen} 有实现但**故意不露给 agent**（5500 只快照在工具循环里太重）。
 * 既然要露，就必须控成本：
 * <ul>
 *   <li>全市场快照结果**进程内缓存 60s**——同一轮对话里换 criteria/limit 不重复拉；</li>
 *   <li>返回只给前 {@code limit} 只（默认 10、上限 20），原始 5500 条快照绝不进工具返回。</li>
 * </ul>
 */
public final class ScreenAbility implements Ability {

    private static final Logger LOG = LoggerFactory.getLogger(ScreenAbility.class);

    /** 快照缓存时长（同一轮对话多次筛选不重复拉全市场）。 */
    static final long CACHE_TTL_MS = 60_000L;
    /** 返回条数上限。 */
    static final int MAX_LIMIT = 20;
    static final int DEFAULT_LIMIT = 10;

    /** 本地兜底缓存 TTL（比实时短：本地数据是收盘快照，不会变；短一点以便新采集后尽快反映）。 */
    static final long LOCAL_CACHE_TTL_MS = 30_000L;

    private final QuoteService quotes;
    private final StockScreener screener;
    private final AccountStore accounts;
    private final com.jujin.harness.market.service.StockInfoIndex stockIndex;
    /** 本地兜底数据源（KLineStore 是 final，抽成接口便于单测注入）。 */
    final LocalCloses localCloses;

    /** 本地最新两根收盘 + 最新交易日（兜底用）。 */
    interface LocalCloses {
        java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses();
        String latestTradeDate();
        java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose> recentCloses(int days);
    }

    /** 缓存：上次全市场筛选信号 + 抓取时间 + 扫描只数 + 数据来源。 */
    private volatile List<ScoringSignal> cachedSignals;
    private volatile int cachedScanned;
    private volatile long cachedAt;
    private volatile String cachedSource = "live";
    private volatile String cachedAsOf;
    /** 抓取计数（单测证明"两次调用只拉一次快照"）。 */
    private volatile int snapshotFetches;

    @Inject
    public ScreenAbility(QuoteService quotes,
                         @Inject("maGoldenCross") StockScreener screener,
                         AccountStore accounts,
                         com.jujin.harness.market.store.KLineStore klineStore,
                         com.jujin.harness.market.service.StockInfoIndex stockIndex) {
        this.quotes = quotes;
        this.screener = screener;
        this.accounts = accounts;
        this.stockIndex = stockIndex;
        this.localCloses = klineStore == null ? null : new LocalCloses() {
            @Override public java.util.Map<String, java.math.BigDecimal[]> latestTwoCloses() {
                return klineStore.latestTwoCloses(com.jujin.harness.market.Market.CN,
                    com.jujin.harness.market.store.KLineStore.Period.DAILY);
            }
            @Override public String latestTradeDate() {
                return klineStore.latestTradeDate(com.jujin.harness.market.Market.CN,
                    com.jujin.harness.market.store.KLineStore.Period.DAILY)
                    .map(java.time.LocalDate::toString).orElse(null);
            }
            @Override public java.util.List<com.jujin.harness.market.store.KLineStore.CodeClose>
                    recentCloses(int days) {
                return klineStore.recentDailyCloses(com.jujin.harness.market.Market.CN,
                    com.jujin.harness.market.store.KLineStore.Period.DAILY, days);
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
        return "用户问「今天有哪些票突破/金叉/值得看」时做全市场筛选。"
            + "单次约 2–5 秒（全市场快照），结果自动截断。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("screen_stocks")
            .description("**用户问「今天有哪些票突破/金叉/值得看」时用这个**；不要用 get_quote 或新闻搜索拼凑。"
                + "全市场筛选（**全市场快照，单次约 2–5 秒**；结果自动截断为 limit 只）。"
                + "实时行情不可用时自动回退本地最近收盘（返回 source=local）。"
                + "用于「今天有哪些票突破/金叉」这类问题。同一轮对话内结果缓存 60 秒。"
                + "只做筛选，不构成买入建议。")
            .param("criteria", "string", false, "筛选条件（目前支持 maGoldenCross，默认它）")
            .param("market", "string", false, "市场（默认 CN）")
            .param("limit", "integer", false, "返回条数（默认 10，上限 20）")
            .readOnly().timeoutMs(60_000)
            .executor(args -> {
                String criteria = args != null && args.getString("criteria") != null
                    ? args.getString("criteria").strip() : "maGoldenCross";
                if (!"maGoldenCross".equals(criteria)) {
                    return "不支持的 criteria: " + criteria + "（目前仅 maGoldenCross）";
                }
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                int limit = DEFAULT_LIMIT;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(MAX_LIMIT, raw));
                return screen(criteria, limit);
            })
            .build());
    }

    /** 执行筛选（缓存命中不重新拉快照）；返回给模型读的文本。 */
    String screen(String criteria, int limit) {
        List<ScoringSignal> signals;
        int scanned;
        String source;
        String asOf;
        boolean cached = false;
        try {
            signals = signalsOrRefresh();
            source = cachedSource;
            asOf = cachedAsOf;
            scanned = cachedScanned;
            cached = snapshotFetches > 1;
            // 实时快照为空（源限流/休市无推送）→ 用本地最近收盘兜底
            if ("live".equals(source) && scanned == 0) {
                var local = localFallback();
                if (local != null && local.scanned() > 0) {
                    signals = local.signals();
                    scanned = local.scanned();
                    source = "local";
                    asOf = local.asOf();
                }
            }
        } catch (Exception e) {
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            LOG.warn("[screen] 全市场快照失败: {}", why);
            return "筛选失败（全市场快照不可用）: " + why;
        }
        var sb = new StringBuilder();
        sb.append("{\"criteria\":\"").append(criteria).append("\",\"scanned\":").append(scanned)
          .append(",\"matched\":").append(signals.size())
          .append(",\"cached\":").append(cached)
          .append(",\"source\":\"").append(source).append('"');
        if (asOf != null) sb.append(",\"asOf\":\"").append(asOf).append('"');
        // 降级：走本地兜底 / 实时源限流冷却
        boolean degraded = "local".equals(source)
            || com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent") > 0;
        sb.append(",\"degraded\":").append(degraded);
        sb.append(",\"stocks\":[");
        int n = Math.min(limit, signals.size());
        for (int i = 0; i < n; i++) {
            var s = signals.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"code\":\"").append(s.code()).append("\",\"signal\":\"")
              .append(s.screenerName()).append("\",\"reason\":\"")
              .append(escape(s.reason())).append("\",\"score\":").append(s.score()).append('}');
        }
        sb.append(']');
        if ("local".equals(source)) {
            // 措辞避开「不可用」：AgentRunner.classifyOutcome 只要输出含这三个字就判工具失败
            // （那是给分析师 failMessage 用的），成功结果会被执行账本误记成失败。
            sb.append(",\"note\":\"实时行情暂缺，基于本地最近收盘（")
              .append(asOf).append("）\"");
            // 与 get_quote/compare_stocks 同风格的降级原因（同样避开"不可用"三字）
            sb.append(",\"degradedReason\":\"").append(degradedReasonFor("local", asOf))
              .append('"');
        }
        sb.append('}');
        return sb.toString();
    }

    /** 本地兜底结果。 */
    record LocalScreen(List<ScoringSignal> signals, int scanned, String asOf) {}

    /**
     * 本地库兜底：用 {@code kline_daily} 最近 30 个交易日算 MA5/MA10/MA20 金叉。
     *
     * <p><b>为什么不喂给线上的 {@link StockScreener}</b>：{@code MaGoldenCrossScreener} 的
     * MA 来自百度实时接口（逐只 HTTP）——本地兜底若仍走它，等于把 5500 次网络请求原样搬过来，
     * 完全违背兜底初衷。这里用本地收盘自算同一套交叉判据。两条 SQL，不逐股扫全历史。
     */
    synchronized LocalScreen localFallback() {
        if (localCloses == null) return null;
        long now = System.currentTimeMillis();
        List<ScoringSignal> cur = cachedSignals;
        if (cur != null && "local".equals(cachedSource) && now - cachedAt <= LOCAL_CACHE_TTL_MS) {
            return new LocalScreen(cur, cachedScanned, cachedAsOf);
        }
        try {
            var rows = localCloses.recentCloses(30);
            if (rows.isEmpty()) return null;
            var byCode = new LinkedHashMap<String, java.util.TreeMap<java.time.LocalDate, java.math.BigDecimal>>();
            for (var r : rows) {
                byCode.computeIfAbsent(r.code(), k -> new java.util.TreeMap<>()).put(r.date(), r.close());
            }
            var signals = new ArrayList<ScoringSignal>();
            for (var e : byCode.entrySet()) {
                var cross = detectCross(e.getValue());
                if (cross != null) {
                    signals.add(new ScoringSignal(e.getKey(), "maGoldenCross(本地)",
                        java.math.BigDecimal.valueOf(cross.score()),
                        cross.reason(), cross.date()));
                }
            }
            signals.sort((a, b) -> b.score().compareTo(a.score()));
            String asOf = localCloses.latestTradeDate();
            cachedSignals = signals;
            cachedScanned = byCode.size();
            cachedAt = System.currentTimeMillis();
            cachedSource = "local";
            cachedAsOf = asOf;
            LOG.info("[screen] 实时快照为空 → 本地兜底 {} 只（{}）→ 命中 {}",
                cachedScanned, asOf, signals.size());
            return new LocalScreen(signals, byCode.size(), asOf);
        } catch (Exception e) {
            LOG.warn("[screen] 本地兜底失败: {}", e.getMessage());
            return null;
        }
    }

    /** 本地金叉判据（与 MaGoldenCrossScreener 同口径：前一日 fast≤slow 且当日 fast>slow）。 */
    static Cross detectCross(java.util.NavigableMap<java.time.LocalDate, java.math.BigDecimal> series) {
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

    private static double[] ma(java.util.List<java.math.BigDecimal> closes, int period) {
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

    /** 降级原因文案（纯函数，便于单测与风格统一）。 */
    static String degradedReasonFor(String source, String asOf) {
        if ("local".equals(source)) {
            return "实时快照为空，使用本地最近收盘（" + asOf + "）";
        }
        long cd = com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent");
        if (cd > 0) return "实时源限流冷却中（剩余 " + cd / 1000 + "s）";
        return null;
    }

    /** 本地判出的单个金叉。 */
    record Cross(String signal, int score, String reason, java.time.LocalDate date) {}

    /** 缓存命中直接返回；否则拉全市场快照并筛选。 */
    private synchronized List<ScoringSignal> signalsOrRefresh() throws Exception {
        long now = System.currentTimeMillis();
        List<ScoringSignal> cur = cachedSignals;
        if (cur != null && now - cachedAt <= CACHE_TTL_MS) return cur;

        var codes = accounts != null ? new ArrayList<>(accounts.universe()) : new ArrayList<String>();
        if (codes.isEmpty()) throw new IllegalStateException(
            "股票 universe 为空（未采集 stock_info 索引）——先跑一次数据采集再筛选");
        var snapshot = quotes.snapshotBatch(codes);
        snapshotFetches++;
        var quotesList = new ArrayList<StockQuote>(snapshot.values());
        var signals = new ArrayList<>(screener.screen(quotesList));
        signals.sort((a, b) -> b.score().compareTo(a.score()));
        cachedSignals = signals;
        cachedScanned = quotesList.size();
        cachedAt = System.currentTimeMillis();
        cachedSource = "live";
        cachedAsOf = null;
        LOG.info("[screen] 全市场快照 {} 只 → 命中 {}（下次 60s 内复用）", cachedScanned, signals.size());
        return signals;
    }

    /** 单测/运维观察：全市场快照被真正拉了几次。 */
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
