package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.BatchDiagnosisService;
import com.jujin.agent.backtest.BacktestConfig;
import com.jujin.agent.backtest.BacktestEngine;
import com.jujin.agent.backtest.BacktestSerializer;
import com.jujin.agent.backtest.KlineMarketDataAccess;
import com.jujin.agent.backtest.PortfolioManager;
import com.jujin.agent.backtest.ScoringSignalProvider;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.trade.GarpStrategy;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.ValueStrategy;
import com.jujin.agent.backtest.WeightCalibrator;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.service.SectorRSService;
import com.jujin.agent.data.service.StockInfoIndex;
import com.jujin.agent.strategy.BatchFactorPipeline;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.RecommendationService;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.EventBus;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.jujin.agent.data.DataUtils.intParam;
import static com.jujin.agent.data.DataUtils.queryParam;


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
                ctx.sendJson(500, Map.of("error", e.getMessage()));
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
                ctx.sendJson(500, Map.of("error", e.getMessage()));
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
                ctx.sendJson(500, Map.of("error", e.getMessage()));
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
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** POST /api/backtest/run — 运行策略回测。 */
    public static final class BacktestRun implements RouteHandler {
        private final BacktestEngine engine;
        private final KlineMarketDataAccess marketData;
        private final BacktestSerializer serializer;
        private final StockInfoIndex stockInfoIndex;
        private final FactorEngine factorEngine;
        private final KlineStore klineStore;
        private final FinDataStore finDataStore;
        private final SectorHeatService sectorHeatService;
        private final SectorRSService sectorRSService;
        private final EventBus eventBus;
        private final BatchFactorPipeline batchPipeline;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject KlineMarketDataAccess marketData,
                           @Inject EventBus eventBus,
                           @Inject BacktestSerializer serializer,
                           @Inject StockInfoIndex stockInfoIndex,
                           @Inject FactorEngine factorEngine,
                           @Inject KlineStore klineStore,
                           @Inject FinDataStore finDataStore,
                           @Inject SectorHeatService sectorHeatService,
                           @Inject SectorRSService sectorRSService,
                           @Inject BatchFactorPipeline batchPipeline) {
            this.engine = engine;
            this.marketData = marketData;
            this.serializer = serializer;
            this.stockInfoIndex = stockInfoIndex;
            this.factorEngine = factorEngine;
            this.klineStore = klineStore;
            this.finDataStore = finDataStore;
            this.sectorHeatService = sectorHeatService;
            this.sectorRSService = sectorRSService;
            this.eventBus = eventBus;
            this.batchPipeline = batchPipeline;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                String startStr = queryParam(ctx, "start", "2025-01-01");
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                double capital = Double.parseDouble(queryParam(ctx, "capital", "1000000"));

                var tradingStrategy = switch (strategyId.toLowerCase()) {
                    case "value", "valuecontrarian" -> new ValueStrategy(
                        StrategyParams.defaultsFor("value").trade(),
                        StrategyParams.defaultsFor("value").timing(),
                        sectorRSService);
                    case "garp", "growth" -> new GarpStrategy();
                    default -> new MomentumStrategy(
                        StrategyParams.momentum().trade(),
                        StrategyParams.momentum().timing())
                        .withTrailingStop(intParam(ctx, "trailingStop", 1) != 0)
                        .withReentryConfirm(intParam(ctx, "reentryConfirmDays", 0))
                        .withBearExitConfirm(intParam(ctx, "bearExitConfirmDays", 3));
                };

                var def = tradingStrategy.definition();
                int warmupDays = intParam(ctx, "warmupDays", 0);
                var config = new BacktestConfig(
                    LocalDate.parse(startStr), LocalDate.parse(endStr),
                    capital, def.benchmarkCode(), warmupDays);

                var provider = new ScoringSignalProvider(tradingStrategy, stockInfoIndex,
                    factorEngine, klineStore, finDataStore, sectorHeatService, batchPipeline)
                    .withHeldDailyScoring(intParam(ctx, "heldDailyScoring", 1) != 0)
                    // 动量/价值默认关闭周K(动量用峰值回撤, 价值回归基本面); GARP 保留周K趋势确认
                    .withWeeklyTrendConfirm(intParam(ctx, "weeklyTrendConfirm",
                        "garp".equals(strategyId) ? 1 : 0) != 0);
                boolean contrarian = "value".equals(strategyId);
                // 组合级风控参数从策略定义派生（策略意图优先），query 参数可覆盖
                var trade = StrategyParams.defaultsFor(strategyId).trade();
                var base = PortfolioManager.PyramidParams.forStrategy(trade);
                var pyramid = new PortfolioManager.PyramidParams(
                    intParam(ctx, "baseLots", base.baseLots()),
                    dblParam(ctx, "addProfit", base.addProfitPct()),
                    intParam(ctx, "addInterval", base.addIntervalDays()),
                    intParam(ctx, "addMax", base.addMax()),
                    dblParam(ctx, "firstAddPct", base.firstAddPct()),
                    dblParam(ctx, "stopLoss", base.stopLossPct()),
                    dblParam(ctx, "trailing", base.trailingPct()),
                    dblParam(ctx, "trailingExit", base.trailingExitPct()),
                    dblParam(ctx, "fullExitBelow", base.trailingFullExitBelowPct()));
                var portfolio = new PortfolioManager(config.initialCapital(),
                    StrategyParams.defaultsFor(strategyId).trade().singleMaxPct() / 100.0,
                    StrategyParams.defaultsFor(strategyId).trade().cashBufferPct() / 100.0,
                    contrarian, null, pyramid);
                var result = engine.runPipelined(config, provider, marketData, portfolio, eventBus);
                serializer.persist(result);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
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

    /** GET /api/batch/weights — 查看当前有效权重。 */
    public static final class WeightsStatus implements RouteHandler {
        public WeightsStatus() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            var resp = new LinkedHashMap<String, Object>();
            for (var def : StrategyDef.values()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("builtin", java.util.Arrays.toString(def.weights()));
                var cal = StrategyWeights.load(def.id());
                if (cal.isPresent()) {
                    m.put("calibrated", java.util.Arrays.toString(cal.get().weights()));
                    m.put("calibratedSharpe", cal.get().sharpe());
                    m.put("calibratedAt", cal.get().calibratedAt().toString());
                    m.put("candidates", cal.get().candidates());
                } else {
                    m.put("calibrated", "none");
                }
                m.put("effective", java.util.Arrays.toString(def.effectiveWeights()));
                resp.put(def.id(), m);
            }
            ctx.sendJson(200, resp);
        }
    }

    /** POST /api/batch/weights/reset — 重置某策略权重到内置默认值。 */
    public static final class WeightsReset implements RouteHandler {
        public WeightsReset() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            String strategy = queryParam(ctx, "strategy", "");
            if (strategy.isBlank()) {
                ctx.sendJson(400, Map.of("error", "strategy parameter required"));
                return;
            }
            StrategyWeights.reset(StrategyDef.fromId(strategy).id());
            ctx.sendJson(200, Map.of("status", "reset", "strategy", strategy));
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                // BacktestSerializer 每次写一份 result_<时间戳>.json — 取目录中最新一份（排除 log.jsonl）
                var dir = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".free-agent", "outputs/backtest");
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
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** POST /api/batch/calibrate — 权重校准（网格搜索+训练/测试+自动保存）。 */
    public static final class CalibrateWeights implements RouteHandler {
        private final WeightCalibrator calibrator;

        public CalibrateWeights(@Inject WeightCalibrator calibrator) {
            this.calibrator = calibrator;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                int steps = intParam(ctx, "steps", 1);
                LocalDate trainStart = parseDate(queryParam(ctx, "trainStart",
                    LocalDate.now().minusMonths(12).toString()));
                LocalDate trainEnd = parseDate(queryParam(ctx, "trainEnd",
                    LocalDate.now().minusMonths(3).toString()));
                LocalDate testStart = parseDate(queryParam(ctx, "testStart",
                    LocalDate.now().minusMonths(3).toString()));
                LocalDate testEnd = parseDate(queryParam(ctx, "testEnd",
                    LocalDate.now().toString()));

                var result = calibrator.calibrate(strategyId, steps,
                    trainStart, trainEnd, testStart, testEnd);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }

        private static LocalDate parseDate(String s) {
            return s == null || s.isBlank() ? LocalDate.now() : LocalDate.parse(s);
        }
    }
}
