package com.jujin.harness.data.handler;

import com.jujin.harness.data.client.HkKLineClient;
import com.jujin.harness.data.client.HkQuoteClient;
import com.jujin.harness.data.client.UsKLineClient;
import com.jujin.harness.data.client.UsQuoteClient;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.db.AdjustmentFactorStore;
import com.jujin.harness.data.db.CorporateEventSyncService;
import com.jujin.harness.data.db.AdjustmentFactorSyncService;
import com.jujin.harness.data.db.CorporateEventStore;
import com.jujin.harness.data.db.DataBackfillService;
import com.jujin.harness.data.db.DataCollector;
import com.jujin.harness.data.db.DataReadinessChecker;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.db.SectorCache;
import com.jujin.harness.data.db.SectorCollector;
import com.jujin.harness.data.GlobalQuote;
import com.jujin.harness.data.indicator.IndicatorService;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.screener.StockScreener;
import com.jujin.harness.data.service.AlertService;
import com.jujin.harness.data.service.FundamentalsRefreshService;
import com.jujin.harness.data.service.QuoteService;
import com.jujin.harness.data.service.SectorAccelerationService;
import com.jujin.harness.data.service.SectorDerivedService;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.data.service.WatchlistStore;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.TickerNormalizer;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import static com.jujin.harness.data.DataUtils.intParam;
import static com.jujin.harness.data.DataUtils.errorMessage;
import static com.jujin.harness.data.DataUtils.pathVar;
import static com.jujin.harness.data.DataUtils.queryParam;


/**
 * Route handlers for DataModule. Each handler is a RouteHandler inner class
 * with {@code @Inject} constructor — the IoC container provides dependencies.
 */
public final class DataHandlers {

    private DataHandlers() {}

    // ── CN quote ────────────────────────────────────────────

    public static final class CnQuote implements RouteHandler {
        private final QuoteService svc;
        public CnQuote(@Inject QuoteService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, svc.snapshot(pathVar(ctx, "code")));
        }
    }

    public static final class CnBatchQuote implements RouteHandler {
        private final QuoteService svc;
        public CnBatchQuote(@Inject QuoteService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                ctx.sendJson(400, Map.of("error", "codes required")); return;
            }
            ctx.sendJson(200, svc.snapshotBatch(Arrays.asList(raw.split(","))));
        }
    }

    public static final class CnKLine implements RouteHandler {
        private final KlineStore repo;
        public CnKLine(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int bars = intParam(ctx, "bars", 250);
            String adj = queryParam(ctx, "adjust");
            ctx.sendJson(200, repo.query(code,
                LocalDate.now().minusDays(bars), LocalDate.now(),
                adj != null && !adj.isBlank() ? adj : KlineStore.ADJUST_QFQ)); // V2 默认前复权
        }
    }

    public static final class CnIndicator implements RouteHandler {
        private final KlineStore repo;
        public CnIndicator(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int days = intParam(ctx, "days", 120);
            var bars = repo.query(code, LocalDate.now().minusDays(days), LocalDate.now(),
                KlineStore.ADJUST_QFQ); // V2
            ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), bars));
        }
    }

    // ── Screen + Data admin ─────────────────────────────────

    public static final class Screen implements RouteHandler {
        private final QuoteService svc;
        private final WatchlistStore wl;
        private final StockScreener screener;
        public Screen(@Inject QuoteService svc, @Inject WatchlistStore wl,
                      @Inject("maGoldenCross") StockScreener screener) {
            this.svc = svc; this.wl = wl; this.screener = screener;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var quotes = svc.snapshotBatch(new ArrayList<>(wl.load(Market.CN)));
            ctx.sendJson(200, screener.screen(new ArrayList<>(quotes.values())));
        }
    }

    public static final class DataCollect implements RouteHandler {
        private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(DataCollect.class);
        private final DataCollector col;
        private final SectorCollector secCol;
        private final SectorDerivedService derivedService;
        private final FundamentalsRefreshService fundamentalsRefresh;
        public DataCollect(@Inject DataCollector col, @Inject SectorCollector secCol,
                           @Inject SectorDerivedService derivedService,
                           @Inject FundamentalsRefreshService fundamentalsRefresh) {
            this.col = col; this.secCol = secCol; this.derivedService = derivedService;
            this.fundamentalsRefresh = fundamentalsRefresh;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            String scope = queryParam(ctx, "scope");
            boolean force = "1".equalsIgnoreCase(queryParam(ctx, "force"))
                || "true".equalsIgnoreCase(queryParam(ctx, "force"));
            if ("all".equalsIgnoreCase(scope)) {
                // 全市场增量采集（stale 判定 + 库内最新增量起点，~5-15 分钟）
                // force=1: 收盘后手动补漏 — 无视 3 天陈旧窗口，只跳过已到最近交易日的股票
                if (col.isCollecting()) {
                    ctx.sendJson(200, Map.of("status", "in_progress",
                        "message", "采集已在运行中，本次触发已忽略"));
                    return;
                }
                Thread.ofVirtual().name(force ? "data-collect-all-force" : "data-collect-all").start(() -> {
                    try {
                        if (force) {
                            int n = col.collectAllMarketsForce();
                            col.markForcePassDay();   // 手动轮同样计入当日上限(启动补采不叠加)
                            LOG.info("Manual collect-all-force done: {} stocks", n);
                        } else {
                            LOG.info("Manual collect-all done: {} stocks", col.collectAllMarkets());
                        }
                    } catch (Exception e) {
                        LOG.warn("Manual collect-all failed: {}", e.getMessage());
                    }
                });
                ctx.sendJson(200, Map.of("status", "started", "scope", "all", "force", force));
                return;
            }
            if (code != null && !code.isBlank()) {
                String norm = com.jujin.harness.data.TickerNormalizer.normalize(
                    code.trim(), Market.detect(code.trim()));
                if (norm.isEmpty()) {
                    ctx.sendJson(400, Map.of("error", "无法识别的股票代码: " + code)); return;
                }
                try {
                    int n = col.collectOne(norm);
                    fundamentalsRefresh.ensureFresh(norm);
                    ctx.sendJson(200, Map.of("collected", n, "code", norm));
                } catch (IOException busy) {
                    ctx.sendJson(200, Map.of("status", "in_progress",
                        "message", busy.getMessage()));
                }
            } else {
                if (col.isCollecting()) {
                    ctx.sendJson(200, Map.of("status", "in_progress",
                        "message", "采集已在运行中，本次触发已忽略"));
                    return;
                }
                int watchlistSize = col.watchlist().size();
                // 异步采集 — 采集是分钟级长任务，同步处理会挂起 HTTP 直到客户端超时。
                // single-flight 守卫保证不会双重采集；结果可经 /data/stats 观察。
                Thread.ofVirtual().name("data-collect-manual").start(() -> {
                    try {
                        fundamentalsRefresh.resetBatch();
                        col.collectWatchlist();
                        int fund = 0;
                        for (String c : col.watchlist()) { fundamentalsRefresh.ensureFresh(c); fund++; }
                        int sec = secCol.collectAll();
                        if (sec == 0) sec = derivedService.deriveAndStore();
                        LOG.info("Manual collect done: {} watchlist, {} fundamentals, {} sectors",
                            watchlistSize, fund, sec);
                    } catch (Exception e) {
                        LOG.warn("Manual collect failed: {}", e.getMessage());
                    }
                });
                ctx.sendJson(200, Map.of("status", "started", "watchlist", watchlistSize,
                    "message", "采集已后台启动，进度见 /data/stats"));
            }
        }
    }

    public static final class DataStats implements RouteHandler {
        private final KlineStore repo;
        private final StockInfoIndex index;
        public DataStats(@Inject KlineStore repo, @Inject StockInfoIndex index) {
            this.repo = repo; this.index = index;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code != null && !code.isBlank()) {
                ctx.sendJson(200, Map.of("code", code, "bars", repo.count(StockIdentity.of(code, Market.detect(code))),
                    "storePath", Path.of(System.getProperty("user.home"), ".free-harness", "kline").toString()));
                return;
            }
            var latestDate = repo.maxTradeDate(Market.CN, KlineStore.Period.DAILY);
            int collected = repo.countDistinctCodes(Market.CN, KlineStore.Period.DAILY,
                LocalDate.now().minusDays(180));
            ctx.sendJson(200, Map.of(
                "totalStocks", index.allCnCodes().size(),
                "collected", collected,
                "latestDate", latestDate.map(LocalDate::toString).orElse("none")));
        }
    }

    public static final class DataFreshness implements RouteHandler {
        private final KlineStore repo;
        private final WatchlistStore watchlist;
        private final StockInfoIndex index;
        public DataFreshness(@Inject KlineStore repo, @Inject WatchlistStore watchlist,
                             @Inject StockInfoIndex index) {
            this.repo = repo; this.watchlist = watchlist; this.index = index;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            var codes = code != null && !code.isBlank()
                ? List.of(TickerNormalizer.normalize(code))
                : new ArrayList<>(watchlist.load(Market.CN));
            var list = new ArrayList<Map<String, Object>>();
            for (String c : codes) {
                var lastDate = repo.latestDate(StockIdentity.of(c, Market.CN));
                String name = index.getIdentity(c) != null ? index.getIdentity(c).name() : "";
                String status = lastDate.map(d ->
                    d.isBefore(LocalDate.now().minusDays(1)) ? "stale" : "fresh").orElse("none");
                list.add(Map.of("code", c, "name", name,
                    "latestDate", lastDate.map(LocalDate::toString).orElse("none"), "status", status));
            }
            ctx.sendJson(200, list);
        }
    }

    // ── Alerts ──────────────────────────────────────────────

    public static final class AlertsList implements RouteHandler {
        private final AlertService alerts;
        public AlertsList(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpContext ctx) throws Exception { ctx.sendJson(200, alerts.list()); }
    }

    public static final class AlertsAdd implements RouteHandler {
        private final AlertService alerts;
        public AlertsAdd(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            String target = queryParam(ctx, "target");
            String dir = queryParam(ctx, "direction");
            if (code == null || target == null) {
                ctx.sendJson(400, Map.of("error", "code and target required")); return;
            }
            alerts.add(code, code, new BigDecimal(target), dir != null ? dir : "above");
            ctx.sendJson(200, Map.of("added", code, "target", target));
        }
    }

    public static final class AlertsRemove implements RouteHandler {
        private final AlertService alerts;
        public AlertsRemove(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code != null) alerts.remove(code);
            ctx.sendJson(200, Map.of("removed", code != null ? code : "all"));
        }
    }

    // ── Watchlist ───────────────────────────────────────────

    public static final class WatchlistGet implements RouteHandler {
        private final WatchlistStore wl;
        public WatchlistGet(@Inject WatchlistStore wl) { this.wl = wl; }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(pathVar(ctx, "market").toUpperCase());
            ctx.sendJson(200, Map.of("market", m.name(), "stocks", wl.load(m)));
        }
    }

    public static final class WatchlistSave implements RouteHandler {
        private final WatchlistStore wl;
        public WatchlistSave(@Inject WatchlistStore wl) { this.wl = wl; }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m;
            try { m = Market.valueOf(pathVar(ctx, "market").toUpperCase()); }
            catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", "unknown market — CN/US/HK")); return;
            }
            String raw = queryParam(ctx, "stocks");
            if (raw == null) {
                ctx.sendJson(400, Map.of("error", "stocks 参数缺失 — 清空请传 stocks= （空值）")); return;
            }
            // 逐项规范化校验：垃圾代码会被采集/缓存路径原样拼进文件名与上游 URL（审计 2026-09）
            var codes = new LinkedHashSet<String>();
            var rejected = new ArrayList<String>();
            for (String item : raw.split(",")) {
                String t = item.trim();
                if (t.isEmpty()) continue;
                String norm = com.jujin.harness.data.TickerNormalizer.normalize(t, m);
                if (norm.isEmpty()) rejected.add(t); else codes.add(norm);
            }
            if (!rejected.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "非法代码", "rejected", rejected)); return;
            }
            wl.save(m, codes);   // 空集合 = 显式清空自选
            ctx.sendJson(200, Map.of("saved", codes.size()));
        }
    }

    // ── US Routes ───────────────────────────────────────────

    public static final class UsQuote implements RouteHandler {
        private final UsQuoteClient client;
        public UsQuote(@Inject UsQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var q = client.fetch(pathVar(ctx, "ticker"));
                if (q == null) { ctx.sendJson(404, Map.of("error", "not found")); return; }
                ctx.sendJson(200, toMap(q));
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class UsBatchQuote implements RouteHandler {
        private final UsQuoteClient client;
        public UsBatchQuote(@Inject UsQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String raw = queryParam(ctx, "codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                var quotes = client.fetchBatch(Arrays.asList(raw.split(",")));
                ctx.sendJson(200, quotes.values().stream().map(DataHandlers::toMap).toList());
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class UsWatchlist implements RouteHandler {
        private final UsQuoteClient client;
        private final WatchlistStore wl;
        public UsWatchlist(@Inject UsQuoteClient client, @Inject WatchlistStore wl) {
            this.client = client; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var quotes = client.fetchBatch(new ArrayList<>(wl.load(Market.US)));
                ctx.sendJson(200, quotes.values().stream().map(DataHandlers::toMap).toList());
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class UsKLine implements RouteHandler {
        private final UsKLineClient client;
        public UsKLine(@Inject UsKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int bars = intParam(ctx, "bars", 120);
                ctx.sendJson(200, toBarList(client.fetch(pathVar(ctx, "ticker"), bars)));
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class UsIndicator implements RouteHandler {
        private final UsKLineClient client;
        public UsIndicator(@Inject UsKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                int count = intParam(ctx, "bars", 120);
                var bars = client.fetch(pathVar(ctx, "ticker"), count);
                ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), (List) bars));
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    // ── HK Routes ───────────────────────────────────────────

    public static final class HkQuote implements RouteHandler {
        private final HkQuoteClient client;
        public HkQuote(@Inject HkQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var q = client.fetch(pathVar(ctx, "code"));
                if (q == null) { ctx.sendJson(404, Map.of("error", "not found")); return; }
                ctx.sendJson(200, toMap(q));
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class HkBatchQuote implements RouteHandler {
        private final HkQuoteClient client;
        public HkBatchQuote(@Inject HkQuoteClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String raw = queryParam(ctx, "codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                var quotes = client.fetchBatch(Arrays.asList(raw.split(",")));
                ctx.sendJson(200, quotes.values().stream().map(DataHandlers::toMap).toList());
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class HkWatchlist implements RouteHandler {
        private final HkQuoteClient client;
        private final WatchlistStore wl;
        public HkWatchlist(@Inject HkQuoteClient client, @Inject WatchlistStore wl) {
            this.client = client; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var quotes = client.fetchBatch(new ArrayList<>(wl.load(Market.HK)));
                ctx.sendJson(200, quotes.values().stream().map(DataHandlers::toMap).toList());
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    public static final class HkKLine implements RouteHandler {
        private final HkKLineClient client;
        public HkKLine(@Inject HkKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String range = queryParam(ctx, "range", "6mo");
                ctx.sendJson(200, toBarList(client.fetchHk(pathVar(ctx, "code"), range)));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    public static final class HkIndicator implements RouteHandler {
        private final HkKLineClient client;
        public HkIndicator(@Inject HkKLineClient client) { this.client = client; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String range = queryParam(ctx, "range", "6mo");
                var bars = client.fetchHk(pathVar(ctx, "code"), range);
                ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), (List) bars));
            } catch (Exception e) { ctx.sendJson(500, Map.of("error", errorMessage(e))); }
        }
    }

    // ── Shared serialization ────────────────────────────────

    static Map<String, Object> toMap(GlobalQuote q) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", q.code()); m.put("name", q.name()); m.put("market", q.market().name());
        putIf(m, "curPrice", q.curPrice()); putIf(m, "lastClose", q.lastClose());
        putIf(m, "open", q.open()); putIf(m, "high", q.high()); putIf(m, "low", q.low());
        if (q.volume() > 0) m.put("volume", q.volume());
        putIf(m, "amount", q.amount()); putIf(m, "pe", q.pe()); putIf(m, "peTtm", q.peTtm()); putIf(m, "pb", q.pb());
        putIf(m, "marketCap", q.marketCap()); putIf(m, "eps", q.eps());
        putIf(m, "high52w", q.high52w()); putIf(m, "low52w", q.low52w());
        putIf(m, "changePct", q.changePctComputed());
        if (q.source() != null) m.put("source", q.source());
        return m;
    }

    private static void putIf(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    static List<Map<String, Object>> toBarList(List<? extends KLineBar> bars) {
        return bars.stream().map(bar -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", bar.date().toString());
            m.put("open", bar.open()); m.put("high", bar.high());
            m.put("low", bar.low()); m.put("close", bar.close());
            m.put("volume", bar.volume());
            m.put("amount", bar.amount());
            return m;
        }).map(m -> (Map<String, Object>) m).toList();
    }

    // ── Sector trend ─────────────────────────────────────────

    public static final class SectorTrend implements RouteHandler {
        private final SectorCache cache;
        public SectorTrend(@Inject SectorCache cache) { this.cache = cache; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String source = queryParam(ctx, "source", "eastmoney");
                String type = queryParam(ctx, "type", "concept");
                int topN = intParam(ctx, "topN", 10);
                // Support explicit from/to or fall back to days window
                String fromStr = queryParam(ctx, "from", null);
                String toStr = queryParam(ctx, "to", null);
                LocalDate to, from;
                if (toStr != null) {
                    to = LocalDate.parse(toStr);
                    from = fromStr != null ? LocalDate.parse(fromStr) : to.minusDays(30);
                } else {
                    to = LocalDate.now();
                    from = to.minusDays(intParam(ctx, "days", 30));
                }
                var data = cache.query(source, type, from, to);
                var hot = SectorCache.findHottest(data, topN);
                var result = new LinkedHashMap<String, Object>();
                result.put("source", source);
                result.put("type", type);
                result.put("days", data.stream().map(d -> Map.of(
                    "date", d.date().toString(),
                    "sectors", d.sectors().stream().limit(topN)
                        .map(s -> Map.of("name", s.name(), "changePct", s.changePct(),
                            "stockCount", s.stockCount(), "leader", s.leader() != null ? s.leader() : ""))
                        .toList()
                )).toList());
                result.put("hottest", hot.stream()
                    .map(h -> Map.of("name", h.name(), "heat", h.heat(),
                        "appearanceDays", h.appearanceDays(), "avgChangePct", h.avgChangePct()))
                    .toList());
                ctx.sendJson(200, result);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    // ── Sector acceleration ────────────────────────────────────

    public static final class SectorAcceleration implements RouteHandler {
        private final SectorAccelerationService service;
        public SectorAcceleration(@Inject SectorAccelerationService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String source = queryParam(ctx, "source", "eastmoney");
                String type = queryParam(ctx, "type", "concept");
                int days = intParam(ctx, "days", 7);
                int topN = intParam(ctx, "topN", 20);
                var data = service.analyze(source, type, days, topN);
                var result = new LinkedHashMap<String, Object>();
                result.put("source", source);
                result.put("type", type);
                result.put("days", days);
                result.put("entries", data);
                ctx.sendJson(200, result);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    // ── Data Backfill ──────────────────────────────────────────

    public static final class BackfillStart implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStart(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String phasesRaw = queryParam(ctx, "phases");
                Set<String> phases = phasesRaw != null
                    ? new HashSet<>(Arrays.asList(phasesRaw.split(","))) : null;
                String codesRaw = queryParam(ctx, "codes");
                List<String> codes = null;
                if (codesRaw != null) {
                    var list = new ArrayList<String>();
                    var bad = new ArrayList<String>();
                    for (String c : codesRaw.split(",")) {
                        String t = c.trim();
                        if (t.isEmpty()) continue;
                        String n = com.jujin.harness.data.TickerNormalizer.normalize(t, Market.detect(t));
                        if (n.isEmpty()) bad.add(t); else list.add(n);
                    }
                    if (!bad.isEmpty()) {
                        ctx.sendJson(400, Map.of("error", "非法代码", "rejected", bad)); return;
                    }
                    codes = list.isEmpty() ? null : list;
                }
                String sinceRaw = queryParam(ctx, "since");
                LocalDate sinceDate = sinceRaw != null ? LocalDate.parse(sinceRaw) : null;
                // 异步执行：回填是小时级长任务，同步跑在 HTTP 请求线程上会被
                // 连接生命周期牵连（实测长请求线程中途消失、running 标志卡死）。
                // 触发后立即返回，进度经 GET /api/data/backfill/progress 轮询。
                final LocalDate sd = sinceDate;
                final Set<String> ph = phases;
                final List<String> cds = codes;
                Thread.ofVirtual().name("backfill-run").start(() -> {
                    try {
                        backfill.backfill(ph, cds, sd);
                    } catch (Exception e) {
                        org.slf4j.LoggerFactory.getLogger(BackfillStart.class)
                            .warn("Backfill task failed: {}", e.getMessage());
                    }
                });
                ctx.sendJson(200, Map.of("status", "started", "phases",
                    phasesRaw != null ? phasesRaw : "all", "since", sinceRaw != null ? sinceRaw : ""));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    public static final class BackfillStatus implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStatus(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var progress = backfill.loadProgress();
                var m = progress.toJson();
                m.put("running", backfill.isRunning());
                ctx.sendJson(200, m);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    public static final class BackfillStop implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStop(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpContext ctx) throws Exception {
            backfill.cancel();
            ctx.sendJson(200, Map.of("status", "cancelling"));
        }
    }

    /**
     * POST /api/data/periods/rebuild?market=CN — 触发周/月线存量全量重建（异步）。
     * GET  同路径 — 查询重建进度。
     *
     * <p>派生逻辑修复（幻影行/边界残 bar）不影响历史窗口外的存量损坏行，
     * 本端点逐码从日线重新派生并范围替换，只读本地日线，无外部 API 依赖。
     */
    public static final class PeriodsRebuild implements RouteHandler {
        private final com.jujin.harness.data.db.PeriodsRebuildService rebuild;
        public PeriodsRebuild(@Inject com.jujin.harness.data.db.PeriodsRebuildService rebuild) {
            this.rebuild = rebuild;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                if ("GET".equalsIgnoreCase(ctx.method())) {
                    ctx.sendJson(200, rebuild.status());
                    return;
                }
                Market market = Market.valueOf(
                    queryParam(ctx, "market", "CN").trim().toUpperCase());
                boolean started = rebuild.start(market);
                ctx.sendJson(started ? 202 : 409, Map.of(
                    "status", started ? "started" : "already-running",
                    "market", market.name()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", "invalid market — use CN/US/HK"));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    // ── Data Readiness ──────────────────────────────────────────

    public static final class ReadinessStatus implements RouteHandler {
        private final DataReadinessChecker checker;
        public ReadinessStatus(@Inject DataReadinessChecker checker) { this.checker = checker; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var report = checker.check();
                ctx.sendJson(200, report.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /**
     * GET/POST /api/data/factors/{code} — 开放复权因子事件机制。
     *
     * <p>GET：查询该股已录入的除权除息事件与因子状态。
     * POST：body 传事件数组（任意来源/手动），写入事件表并立即生成
     * 每日因子 — 传事件参数即可完成某只股票的复权。
     *
     * <pre>
     * POST /api/data/factors/600183
     * [{"exDate":"2026-06-05","dividendPerShare":0.8,"perShareBonus":0,
     *   "allotmentRatio":0,"allotmentPrice":0}]
     * </pre>
     */
    public static final class FactorEvents implements RouteHandler {
        private final CorporateEventStore eventStore;
        private final AdjustmentFactorSyncService factorSync;
        private final AdjustmentFactorStore factorStore;
        public FactorEvents(@Inject CorporateEventStore eventStore,
                            @Inject AdjustmentFactorSyncService factorSync,
                            @Inject AdjustmentFactorStore factorStore) {
            this.eventStore = eventStore;
            this.factorSync = factorSync;
            this.factorStore = factorStore;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = pathVar(ctx, "code");
            String norm = com.jujin.harness.data.TickerNormalizer.normalize(code, Market.CN);
            if (norm.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码: " + code)); return;
            }
            code = norm;
            if ("POST".equalsIgnoreCase(ctx.method())) {
                String mode = queryParam(ctx, "mode");
                if ("ratio".equalsIgnoreCase(mode)) {
                    // 强制比值法重算（无视事件表）— 恢复完整因子的重算入口
                    int factors = factorSync.forceSyncFromRatio(code);
                    ctx.sendJson(200, Map.of("code", code, "mode", "ratio",
                        "factorsGenerated", factors));
                    return;
                }
                String body = ctx.bodyText();
                if (body == null || body.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "body 为空 — 传事件 JSON 数组"));
                    return;
                }
                var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(body);
                if (arr == null || arr.isEmpty()) {
                    ctx.sendJson(400, Map.of("error", "事件数组为空"));
                    return;
                }
                var events = new java.util.ArrayList<CorporateEventStore.CorporateEvent>();
                for (int i = 0; i < arr.size(); i++) {
                    var it = arr.getObject(i);
                    if (it == null) continue;
                    events.add(new CorporateEventStore.CorporateEvent(
                        java.time.LocalDate.parse(it.getString("exDate")),
                        it.getBigDecimal("dividendPerShare"),
                        it.getBigDecimal("perShareBonus"),
                        it.getBigDecimal("allotmentRatio"),
                        it.getBigDecimal("allotmentPrice"),
                        "manual"));
                }
                int written = eventStore.upsertEvents(code, Market.CN, events);
                int factors = factorSync.syncFromEvents(code);
                ctx.sendJson(200, Map.of("code", code, "eventsWritten", written,
                    "factorsGenerated", factors));
                return;
            }
            // GET — 事件 + 因子状态
            var events = eventStore.events(code, Market.CN);
            var out = new java.util.ArrayList<java.util.Map<String, Object>>();
            for (var e : events) {
                out.add(java.util.Map.of("exDate", e.exDate().toString(),
                    "dividendPerShare", e.dividendPerShare(),
                    "perShareBonus", e.perShareBonus(),
                    "allotmentRatio", e.allotmentRatio(),
                    "allotmentPrice", e.allotmentPrice(),
                    "source", e.source()));
            }
            ctx.sendJson(200, java.util.Map.of("code", code,
                "events", out,
                "factorCount", factorStore.count(code, Market.CN)));
        }
    }

    // ── 覆盖账本（V3）────────────────────────────────────────────

    /** GET /api/data/coverage[?asOf=YYYY-MM-DD] — 落后清单（最新事实层交易日早于 asOf）。 */
    public static final class Coverage implements RouteHandler {
        private final KlineStore repo;
        public Coverage(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String asOfRaw = queryParam(ctx, "asOf");
            java.time.LocalDate asOf = asOfRaw != null && !asOfRaw.isBlank()
                ? java.time.LocalDate.parse(asOfRaw)
                : com.jujin.harness.data.TradingCalendar.adjustToLastTradingDay(
                    java.time.LocalDate.now(), Market.CN);
            var missing = repo.coverageMissingBefore(Market.CN, KlineStore.Period.DAILY, asOf);
            var list = new java.util.ArrayList<java.util.Map<String, Object>>(missing.size());
            for (var r : missing) {
                var m = new java.util.HashMap<String, Object>();
                m.put("code", r.code());
                m.put("firstDate", r.firstDate() != null ? r.firstDate().toString() : null);
                m.put("lastDate", r.lastDate() != null ? r.lastDate().toString() : null);
                m.put("bars", r.bars());
                m.put("factorFirstDate", r.factorFirstDate() != null ? r.factorFirstDate().toString() : null);
                m.put("factorLastDate", r.factorLastDate() != null ? r.factorLastDate().toString() : null);
                m.put("factorVersion", r.factorVersion());
                list.add(m);
            }
            ctx.sendJson(200, java.util.Map.of(
                "asOf", asOf.toString(), "market", "CN", "missing", missing.size(), "codes", list));
        }
    }

    // ── 事件驱动因子（V3-D）───────────────────────────────────────

    /** POST /api/data/events/sync?code=600519 — hithink 事件→事件表→本地重建因子。 */
    public static final class EventSync implements RouteHandler {
        private final CorporateEventSyncService sync;
        public EventSync(@Inject CorporateEventSyncService sync) { this.sync = sync; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code == null || code.isBlank()) {
                ctx.sendJson(400, java.util.Map.of("error", "code required"));
                return;
            }
            int n = sync.syncFromHithink(com.jujin.harness.data.TickerNormalizer.normalize(code));
            ctx.sendJson(200, java.util.Map.of("code", code, "rebuiltFactors", n));
        }
    }

    /** GET /api/data/events/audit?code=600519 — 事件源质量评估（事件法 vs 比值法）。 */
    public static final class EventAudit implements RouteHandler {
        private final CorporateEventSyncService sync;
        public EventAudit(@Inject CorporateEventSyncService sync) { this.sync = sync; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code == null || code.isBlank()) {
                ctx.sendJson(400, java.util.Map.of("error", "code required"));
                return;
            }
            ctx.sendJson(200, sync.evaluate(com.jujin.harness.data.TickerNormalizer.normalize(code)));
        }
    }

    // ── 事件批量导入（V3-D 权威事件层，如官方 adjustment-factors dump）────────

    /**
     * POST /api/data/events/import
     * body: {"source":"hithink-dump","events":[{"code":"600519","exDate":"2026-06-26",
     *        "dividendPerShare":28.02423,"perShareBonus":0,"allotmentRatio":0,"allotmentPrice":0}, ...]}
     * 批量写入 corporate_events（幂等，同 code+ex_date 覆盖）；<b>只建事件层、不重建因子</b>
     * （官方 dump 为权威观测源；因子口径维持比值逐日，见 data-layer-v3.md）。
     */
    public static final class EventsImport implements RouteHandler {
        private final CorporateEventStore eventStore;
        public EventsImport(@Inject CorporateEventStore eventStore) { this.eventStore = eventStore; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String body = ctx.bodyText();
            if (body == null || body.isBlank()) {
                ctx.sendJson(400, java.util.Map.of("error", "body 为空"));
                return;
            }
            var root = com.jujin.freeway.commons.json.JsonUtils.parseObject(body);
            if (root == null) {
                ctx.sendJson(400, java.util.Map.of("error", "JSON 解析失败"));
                return;
            }
            String source = root.getString("source");
            if (source == null || source.isBlank()) source = "import";
            var arr = root.getArray("events");
            if (arr == null || arr.isEmpty()) {
                ctx.sendJson(400, java.util.Map.of("error", "events 数组为空"));
                return;
            }
            var byCode = new java.util.LinkedHashMap<String, java.util.List<CorporateEventStore.CorporateEvent>>();
            for (int i = 0; i < arr.size(); i++) {
                var it = arr.getObject(i);
                if (it == null) continue;
                String code = it.getString("code");
                if (code == null || code.isBlank()) continue;
                byCode.computeIfAbsent(code, k -> new java.util.ArrayList<>()).add(
                    new CorporateEventStore.CorporateEvent(
                        java.time.LocalDate.parse(it.getString("exDate")),
                        it.getBigDecimal("dividendPerShare"),
                        it.getBigDecimal("perShareBonus"),
                        it.getBigDecimal("allotmentRatio"),
                        it.getBigDecimal("allotmentPrice"),
                        source));
            }
            int written = 0;
            var perCode = new java.util.HashMap<String, Integer>();
            for (var en : byCode.entrySet()) {
                int n = eventStore.upsertEvents(en.getKey(), Market.CN, en.getValue());
                written += n;
                perCode.put(en.getKey(), en.getValue().size());
            }
            ctx.sendJson(200, java.util.Map.of("status", "ok", "source", source,
                "codes", byCode.size(), "eventsWritten", written, "perCode", perCode));
        }
    }
}
