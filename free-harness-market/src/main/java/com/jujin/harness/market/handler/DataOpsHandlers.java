package com.jujin.harness.market.handler;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.collector.DataBackfillService;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.collector.PeriodsRebuildService;
import com.jujin.harness.market.collector.SectorCollector;
import com.jujin.harness.market.service.FundamentalsRefreshService;
import com.jujin.harness.market.service.SectorDerivedService;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.service.DataReadinessService;
import com.jujin.harness.market.store.KLineStore;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 数据运维路由：采集 / 统计 / 新鲜度 / 回填 / 周月线重建 / 就绪度。 */
public final class DataOpsHandlers {

    private DataOpsHandlers() {}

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
        @Override public void handle(HttpExchange ctx) throws Exception {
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
                String norm = TickerNormalizer.normalize(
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
        private final KLineStore repo;
        private final StockInfoIndex index;
        private final DataCollector collector;
        public DataStats(@Inject KLineStore repo, @Inject StockInfoIndex index,
                         @Inject DataCollector collector) {
            this.repo = repo; this.index = index; this.collector = collector;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code != null && !code.isBlank()) {
                ctx.sendJson(200, Map.of("code", code, "bars", repo.count(StockIdentity.of(code, Market.detect(code))),
                    "storePath", DataLayout.marketDb().toString()));
                return;
            }
            var latestDate = repo.maxTradeDate(Market.CN, KLineStore.Period.DAILY);
            int collected = repo.countDistinctCodes(Market.CN, KLineStore.Period.DAILY,
                com.jujin.harness.market.TimeUtils.nowCn().minusDays(180));
            var out = new java.util.LinkedHashMap<String, Object>();
            out.put("totalStocks", index.allCnCodes().size());
            out.put("collected", collected);
            out.put("latestDate", latestDate.map(LocalDate::toString).orElse("none"));
            out.put("fallback", collector.lastFallbackStats());
            // A10：查询失败累计数——区分"空数据"与"DB 故障"（0 = 自启动以来无查询失败）
            out.put("klineQueryFailures", repo.queryFailureCount());
            // 分析层 manifest 摘要 + 读取/回退/连接池指标（与 /api/metrics.analytics 同源）
            out.put("analytics", com.jujin.harness.market.analytics.DuckDbAnalyticsReader.statusSnapshot());
            ctx.sendJson(200, out);
        }
    }

    public static final class DataFreshness implements RouteHandler {
        private final KLineStore repo;
        private final AccountStore accounts;
        private final StockInfoIndex index;
        public DataFreshness(@Inject KLineStore repo, @Inject AccountStore accounts,
                             @Inject StockInfoIndex index) {
            this.repo = repo; this.accounts = accounts; this.index = index;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            var codes = code != null && !code.isBlank()
                ? List.of(TickerNormalizer.normalize(code))
                : new ArrayList<>(accounts.universe());
            var list = new ArrayList<Map<String, Object>>();
            for (String c : codes) {
                var lastDate = repo.latestDate(StockIdentity.of(c, Market.CN));
                String name = index.getIdentity(c) != null ? index.getIdentity(c).name() : "";
                String status = lastDate.map(d ->
                    d.isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(1)) ? "stale" : "fresh").orElse("none");
                list.add(Map.of("code", c, "name", name,
                    "latestDate", lastDate.map(LocalDate::toString).orElse("none"), "status", status));
            }
            ctx.sendJson(200, list);
        }
    }

    public static final class BackfillStart implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStart(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
                        String n = TickerNormalizer.normalize(t, Market.detect(t));
                        if (n.isEmpty()) bad.add(t); else list.add(n);
                    }
                    if (!bad.isEmpty()) {
                        ctx.sendJson(400, Map.of("error", "非法代码", "rejected", bad)); return;
                    }
                    codes = list.isEmpty() ? null : list;
                }
                String sinceRaw = queryParam(ctx, "since");
                LocalDate sinceDate = sinceRaw != null ? LocalDate.parse(sinceRaw) : null;
                // 地板以下明确拒绝（400），不静默钳制——静默改道会让调用方以为补到了
                if (com.jujin.harness.market.collect.CollectSettings.beforeFloor(sinceDate)) {
                    ctx.sendJson(400, Map.of("error",
                        com.jujin.harness.market.collect.CollectSettings.floorMessage(sinceDate),
                        "floor", com.jujin.harness.market.collect.CollectSettings.klineEarliest().toString()));
                    return;
                }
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
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                var progress = backfill.loadProgress();
                var m = progress.toJson();
                m.put("running", backfill.isRunning());
                // 当前取数源（tencent/eastmoney）与暂停信息——与 get_backfill_progress 同口径
                m.put("source", backfill.currentSource());
                m.put("sourceSticky", backfill.eastmoneySticky());
                m.put("normalizerRejected", backfill.normalizerRejected());
                var paused = backfill.pausedReason();
                if (paused != null) m.put("pausedReason", paused);
                if (backfill.pausedUntilIso() != null) m.put("pausedUntil", backfill.pausedUntilIso());
                ctx.sendJson(200, m);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    public static final class BackfillStop implements RouteHandler {
        private final DataBackfillService backfill;
        public BackfillStop(@Inject DataBackfillService backfill) { this.backfill = backfill; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
        private final PeriodsRebuildService rebuild;
        public PeriodsRebuild(@Inject PeriodsRebuildService rebuild) {
            this.rebuild = rebuild;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                if ("GET".equalsIgnoreCase(ctx.method())) {
                    ctx.sendJson(200, rebuild.status());
                    return;
                }
                Market market = Market.parse(queryParam(ctx, "market", "CN"));
                boolean started = rebuild.start(market);
                ctx.sendJson(started ? 202 : 409, Map.of(
                    "status", started ? "started" : "already-running",
                    "market", market.name()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", "invalid market — use CN"));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /**
     * POST /api/data/coverage/rebuild?market=CN&period=DAILY — 覆盖账本全量重建（同步）。
     *
     * <p>一次性校正：账本行完全按事实层明细重算。用于消除绕过 KLineStore 直写
     * SQL（补数脚本）造成的历史滞后——不校正则采集把已 fresh 股票当 stale 反复重采。
     * 数据量级下同步执行（单表聚合，秒级）。
     */
    public static final class CoverageRebuild implements RouteHandler {
        private final KLineStore store;
        public CoverageRebuild(@Inject KLineStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                Market market = Market.parse(queryParam(ctx, "market", "CN"));
                String p = queryParam(ctx, "period", "DAILY").toUpperCase();
                KLineStore.Period period = KLineStore.Period.valueOf(p);
                int rows = store.rebuildCoverage(market, period);
                ctx.sendJson(200, Map.of("status", "rebuilt", "market", market.name(),
                    "period", period.name(), "rows", rows));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", "invalid market/period — market=CN, period=DAILY|WEEKLY|MONTHLY"));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    public static final class ReadinessStatus implements RouteHandler {
        private final DataReadinessService checker;
        public ReadinessStatus(@Inject DataReadinessService checker) { this.checker = checker; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                var report = checker.check();
                ctx.sendJson(200, report.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }
}
