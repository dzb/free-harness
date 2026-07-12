package com.jujin.agent.analysis.handler;

import com.jujin.agent.strategy.BatchDiagnosisService;
import com.jujin.agent.strategy.RecommendationService;
import com.jujin.agent.backtest.WeightCalibrator;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.agent.backtest.BacktestEngine;
import com.jujin.agent.backtest.BacktestConfig;
import com.jujin.agent.backtest.BacktestSerializer;
import com.jujin.agent.backtest.KlineMarketDataAccess;
import com.jujin.agent.backtest.PortfolioManager;
import com.jujin.agent.backtest.ScoringSignalProvider;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.GarpStrategy;
import com.jujin.agent.backtest.trade.ValueStrategy;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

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

    /** POST /api/batch/calibrate — 运行权重校准。 */
    public static final class BatchCalibrate implements RouteHandler {
        private final BacktestEngine engine;
        private final KlineMarketDataAccess marketData;
        private final BacktestSerializer serializer;
        private final StockInfoIndex stockInfoIndex;
        private final KlineStore klineStore;
        private final FundamentalsCache fundamentalsCache;
        private final NewsCache newsCache;
        private final com.jujin.agent.strategy.SectorHeatService sectorHeatService;

        public BatchCalibrate(@Inject BacktestEngine engine,
                               @Inject KlineMarketDataAccess marketData,
                               @Inject BacktestSerializer serializer,
                               @Inject StockInfoIndex stockInfoIndex,
                               @Inject KlineStore klineStore,
                               @Inject FundamentalsCache fundamentalsCache,
                               @Inject NewsCache newsCache,
                               @Inject com.jujin.agent.strategy.SectorHeatService sectorHeatService) {
            this.engine = engine;
            this.marketData = marketData;
            this.serializer = serializer;
            this.stockInfoIndex = stockInfoIndex;
            this.klineStore = klineStore;
            this.fundamentalsCache = fundamentalsCache;
            this.newsCache = newsCache;
            this.sectorHeatService = sectorHeatService;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                int steps = intParam(ctx, "steps", 3);

                // 日期：默认 train 18个月 → test 12个月
                LocalDate today = LocalDate.now();
                LocalDate testStart = today.minusMonths(12);
                LocalDate trainStart = testStart.minusMonths(18);
                String trainStartStr = queryParam(ctx, "trainStart", trainStart.toString());
                String trainEndStr = queryParam(ctx, "trainEnd", testStart.minusDays(1).toString());
                String testStartStr = queryParam(ctx, "testStart", testStart.toString());
                String testEndStr = queryParam(ctx, "testEnd", today.toString());

                var tradingStrategy = switch (strategyId.toLowerCase()) {
                    case "value", "valuecontrarian" -> new ValueStrategy();
                    case "garp", "growth" -> new GarpStrategy();
                    default -> new MomentumStrategy();
                };

                var baseDef = tradingStrategy.definition();
                var weightGrid = WeightCalibrator.generateWeightGrid(baseDef, steps);
                var thresholdGrid = WeightCalibrator.generateThresholdGrid();
                var scorer = new ScoringSignalProvider(tradingStrategy, stockInfoIndex,
                    klineStore, fundamentalsCache, newsCache, sectorHeatService);

                var calibrator = new WeightCalibrator(engine, marketData, serializer, scorer);
                var calResult = calibrator.calibrate(tradingStrategy, weightGrid, thresholdGrid,
                    LocalDate.parse(trainStartStr), LocalDate.parse(trainEndStr),
                    LocalDate.parse(testStartStr), LocalDate.parse(testEndStr));

                var resp = new LinkedHashMap<String, Object>();
                resp.put("strategy", strategyId);
                resp.put("benchmark", baseDef.benchmarkCode());
                resp.put("candidates", weightGrid.size() * thresholdGrid.size());
                resp.put("trainStart", trainStartStr);
                resp.put("trainEnd", trainEndStr);
                resp.put("testStart", testStartStr);
                resp.put("testEnd", testEndStr);
                resp.put("bestWeights", calResult.bestWeights() != null
                    ? java.util.Arrays.toString(calResult.bestWeights()) : "N/A");
                resp.put("bestSharpe", calResult.bestSharpe());
                resp.put("bestScore", calResult.bestScore());
                resp.put("overfit", calResult.overfit());
                resp.put("autoSaved", !calResult.overfit() && calResult.bestScore() > 0);
                resp.put("allResults", calResult.allResults());
                ctx.sendJson(200, resp);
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
        private final KlineStore klineStore;
        private final FundamentalsCache fundamentalsCache;
        private final NewsCache newsCache;
        private final com.jujin.agent.strategy.SectorHeatService sectorHeatService;

        public BacktestRun(@Inject BacktestEngine engine,
                           @Inject KlineMarketDataAccess marketData,
                           @Inject BacktestSerializer serializer,
                           @Inject StockInfoIndex stockInfoIndex,
                           @Inject KlineStore klineStore,
                           @Inject FundamentalsCache fundamentalsCache,
                           @Inject NewsCache newsCache,
                           @Inject com.jujin.agent.strategy.SectorHeatService sectorHeatService) {
            this.engine = engine;
            this.marketData = marketData;
            this.serializer = serializer;
            this.stockInfoIndex = stockInfoIndex;
            this.klineStore = klineStore;
            this.fundamentalsCache = fundamentalsCache;
            this.newsCache = newsCache;
            this.sectorHeatService = sectorHeatService;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String strategyId = queryParam(ctx, "strategy", "momentum");
                int topN = intParam(ctx, "topN", 30);
                String startStr = queryParam(ctx, "start", "2025-01-01");
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                double capital = Double.parseDouble(queryParam(ctx, "capital", "1000000"));

                int timing5 = intParam(ctx, "timing5", 75);
                int timing3 = intParam(ctx, "timing3", 60);
                int timing1 = intParam(ctx, "timing1", 45);

                var tradingStrategy = switch (strategyId.toLowerCase()) {
                    case "value", "valuecontrarian" -> new ValueStrategy();
                    case "garp", "growth" -> new GarpStrategy();
                    default -> new MomentumStrategy(timing5, timing3, timing1);
                };

                var def = tradingStrategy.definition();
                var config = new BacktestConfig(
                    LocalDate.parse(startStr), LocalDate.parse(endStr),
                    capital,
                    BacktestConfig.DEFAULT_STAMP_TAX,
                    BacktestConfig.DEFAULT_COMMISSION,
                    BacktestConfig.DEFAULT_SLIPPAGE,
                    def.benchmarkCode());  // 每种策略用自己的基准

                var provider = new ScoringSignalProvider(tradingStrategy, stockInfoIndex,
                    klineStore, fundamentalsCache, newsCache, sectorHeatService);
                var portfolio = new PortfolioManager(config.initialCapital(),
                    StrategyParams.defaultsFor(strategyId).trade().singleMaxPct() / 100.0,
                    StrategyParams.defaultsFor(strategyId).trade().cashBufferPct() / 100.0);
                var result = engine.run(config, provider, marketData, portfolio);
                serializer.persist(result);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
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
                var f = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".freeway-agent",
                    "diagnosis/backtest/latest_result.json");
                if (!java.nio.file.Files.exists(f)) {
                    ctx.sendJson(404, Map.of("error", "no backtest result"));
                    return;
                }
                var json = java.nio.file.Files.readString(f);
                ctx.sendJson(200, com.jujin.freeway.commons.json.JsonUtils.parse(json));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }
}
