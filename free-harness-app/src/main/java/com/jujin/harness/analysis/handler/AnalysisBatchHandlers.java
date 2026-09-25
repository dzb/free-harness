package com.jujin.harness.analysis.handler;

import com.jujin.harness.analysis.BatchDiagnosisService;
import com.jujin.harness.backtest.BacktestConfig;
import com.jujin.harness.backtest.BacktestGuard;
import com.jujin.harness.backtest.BacktestEngine;
import com.jujin.harness.backtest.BacktestSerializer;
import com.jujin.harness.strategy.runtime.KlineMarketDataAccess;
import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.backtest.StrategyPluginRegistry;
import com.jujin.harness.strategy.momentum.MomentumStrategy;
import com.jujin.harness.strategy.runtime.StrategyDescriptor;
import com.jujin.harness.strategy.RecommendationService;
import com.jujin.harness.strategy.StrategyDef;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.jujin.harness.data.DataUtils.intParam;
import static com.jujin.harness.data.DataUtils.queryParam;
import static com.jujin.harness.data.DataUtils.errorMessage;


/**
 * Batch diagnosis route handlers — scoring, status, and query.
 */
public final class AnalysisBatchHandlers {

    private AnalysisBatchHandlers() {}

    /** POST /api/batch/run — 触发一次全量评分。 */
    public static final class BatchRun implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchRun(@Inject BatchDiagnosisService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                if (service.isRunning()) {
                    ctx.sendJson(409, Map.of("error", "already running"));
                    return;
                }
                var result = service.run();
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** GET /api/batch/status — 查看运行状态。 */
    public static final class BatchStatus implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchStatus(@Inject BatchDiagnosisService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var status = service.getLastStatus();
                var m = status.toJson();
                m.put("running", service.isRunning());
                ctx.sendJson(200, m);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** GET /api/batch/scores — 查询评分结果。 */
    public static final class BatchScores implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchScores(@Inject BatchDiagnosisService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String dateStr = queryParam(ctx, "date", LocalDate.now().toString());
                int topN = intParam(ctx, "topN", 50);
                String strategy = queryParam(ctx, "strategy");
                var date = LocalDate.parse(dateStr);
                var scores = service.queryScores(date, topN, strategy);
                var result = new LinkedHashMap<String, Object>();
                result.put("date", dateStr);
                result.put("count", scores.size());
                result.put("strategy", strategy != null ? strategy : "all");
                result.put("scores", scores.stream().map(s -> (Map<String, Object>) s.toJson()).toList());
                ctx.sendJson(200, result);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** DELETE /api/batch — 取消运行中的评分。 */
    public static final class BatchStop implements RouteHandler {
        private final BatchDiagnosisService service;
        public BatchStop(@Inject BatchDiagnosisService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            service.cancel();
            ctx.sendJson(200, Map.of("status", "cancelling"));
        }
    }

    /** GET /api/batch/recommendations — 查看荐股。 */
    public static final class BatchRecommendations implements RouteHandler {
        private final RecommendationService service;
        public BatchRecommendations(@Inject RecommendationService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var rec = service.getLatest();
                if (rec == null) {
                    ctx.sendJson(404, Map.of("error", "no recommendations available",
                        "hint", "run POST /api/batch/run first"));
                    return;
                }
                ctx.sendJson(200, rec.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** POST /api/backtest/run — 运行策略回测。 */
    public static final class BacktestRun implements RouteHandler {
        private final BacktestEngine engine;
        private final KlineMarketDataAccess marketData;
        private final BacktestSerializer serializer;
        private final EventBus eventBus;
        private final StrategyPluginRegistry registry;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject KlineMarketDataAccess marketData,
                           @Inject EventBus eventBus,
                           @Inject BacktestSerializer serializer,
                           @Inject StrategyPluginRegistry registry) {
            this.engine = engine;
            this.marketData = marketData;
            this.serializer = serializer;
            this.eventBus = eventBus;
            this.registry = registry;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            if (!BacktestGuard.begin()) {
                ctx.sendJson(409, Map.of("error", "回测已在运行中 — 组合回测串行执行，请等待完成"));
                return;
            }
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                String canonical = StrategyDef.fromId(strategyId).id();
                boolean valueStrategy = "value".equals(canonical);
                String startStr = queryParam(ctx, "start", "2025-01-01");
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                double capital = Double.parseDouble(queryParam(ctx, "capital", "1000000"));

                // 策略构造收敛到插件: 宿主只按规范 id 取插件, 不直接 new 具体策略
                var descriptor = (StrategyDescriptor) registry.require(canonical);
                var tradingStrategy = descriptor.createStrategy();
                // 动量专属探索参数仍可由 query 覆盖 (类型收窄到实现类)
                if (tradingStrategy instanceof MomentumStrategy ms) {
                    ms.withTrailingStop(intParam(ctx, "trailingStop", 1) != 0)
                        .withReentryConfirmTradingDays(intParam(ctx, "reentryConfirmDays", 0))
                        .withBearExitConfirmTradingDays(intParam(ctx, "bearExitConfirmDays", 3));
                }

                int warmupDays = intParam(ctx, "warmupDays", 0);
                var config = new BacktestConfig(
                    LocalDate.parse(startStr), LocalDate.parse(endStr),
                    capital, descriptor.benchmarkCode(), warmupDays);

                var provider = descriptor.createScoringProvider(tradingStrategy)
                    // VALUE 基本面低频，默认不按日重算持仓分，避免一日评分噪音触发换股；可显式传 1 覆盖
                    .withHeldDailyScoring(intParam(ctx, "heldDailyScoring", valueStrategy ? 0 : 1) != 0)
                    // 价值策略暂不做逆击回补：此前 4 次回补属于高频调仓，先隔离该执行变量
                    .withCounterStrikeBuyBack(!valueStrategy)
                    // 动量/价值默认关闭周K(动量用峰值回撤, 价值回归基本面); GARP 保留周K趋势确认
                    .withWeeklyTrendConfirm(intParam(ctx, "weeklyTrendConfirm",
                        "garp".equals(canonical) ? 1 : 0) != 0);
                // 组合级风控参数从策略描述派生（策略意图优先），query 参数可覆盖
                var base = descriptor.pyramid();
                var pyramid = new PortfolioManager.PyramidParams(
                    intParam(ctx, "baseLots", base.baseLots()),
                    dblParam(ctx, "addProfit", base.addProfitPct()),
                    intParam(ctx, "addInterval", base.addIntervalDays()),
                    intParam(ctx, "addMax", base.addMax()),
                    dblParam(ctx, "firstAddPct", base.firstAddPct()),
                    dblParam(ctx, "stopLoss", base.stopLossPct()),
                    dblParam(ctx, "trailing", base.trailingPct()),
                    dblParam(ctx, "trailingExit", base.trailingExitPct()),
                    dblParam(ctx, "fullExitBelow", base.trailingFullExitBelowPct()),
                    dblParam(ctx, "wideStop", base.wideStopLossPct()));
                var portfolio = new PortfolioManager(config.initialCapital(),
                    descriptor.singleMaxPct() / 100.0,
                    descriptor.cashBufferPct() / 100.0,
                    valueStrategy, null, pyramid);
                var result = engine.runPipelined(config, provider, marketData, portfolio, eventBus);
                serializer.persist(result);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            } finally {
                BacktestGuard.end();
            }
        }
    }

    private static double dblParam(HttpContext ctx, String name, double def) {
        try {
            return Double.parseDouble(queryParam(ctx, name, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                // BacktestSerializer 每次写一份 result_<时间戳>.json — 取目录中最新一份（排除 log.jsonl）
                var dir = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".free-harness", "outputs/backtest");
                if (!java.nio.file.Files.isDirectory(dir)) {
                    ctx.sendJson(404, Map.of("error", "no backtest result"));
                    return;
                }
                try (var stream = java.nio.file.Files.list(dir)) {
                    var latest = stream
                        .filter(p -> p.getFileName().toString().endsWith(".json")
                            && !p.getFileName().toString().equals("log.jsonl"))
                        .max(java.util.Comparator.comparingLong(p -> {
                            try { return java.nio.file.Files.getLastModifiedTime(p).toMillis(); }
                            catch (Exception e) { return 0L; }
                        }));
                    if (latest.isEmpty()) {
                        ctx.sendJson(404, Map.of("error", "no backtest result"));
                        return;
                    }
                    var json = java.nio.file.Files.readString(latest.get());
                    ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
                }
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }
}
