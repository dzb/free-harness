package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.BatchDiagnosisService;
import com.jujin.agent.analysis.KellyCalibrationService;
import com.jujin.agent.analysis.RecommendationService;
import com.jujin.agent.analysis.StrategyBacktestService;
import com.jujin.agent.analysis.StrategyBacktestService.BacktestConfig;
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

    /** POST /api/batch/calibrate — 运行凯利公式校准。 */
    public static final class BatchCalibrate implements RouteHandler {
        private final KellyCalibrationService service;
        public BatchCalibrate(@Inject KellyCalibrationService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var result = service.calibrate(0.3);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** POST /api/backtest/run — 运行策略回测。 */
    public static final class BacktestRun implements RouteHandler {
        private final StrategyBacktestService service;
        public BacktestRun(@Inject StrategyBacktestService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String strategy = queryParam(ctx, "strategy", "momentum");
                int topN = intParam(ctx, "topN", 30);
                int rebalanceDays = intParam(ctx, "rebalanceDays", 20);
                String startStr = queryParam(ctx, "start", "2025-01-01");
                String endStr = queryParam(ctx, "end", LocalDate.now().toString());
                var config = new BacktestConfig(strategy, topN, rebalanceDays,
                    LocalDate.parse(startStr), LocalDate.parse(endStr), null);
                var result = service.run(config);
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果。 */
    public static final class BacktestLatest implements RouteHandler {
        private final StrategyBacktestService service;
        public BacktestLatest(@Inject StrategyBacktestService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var result = service.loadLatest();
                if (result == null) { ctx.sendJson(404, Map.of("error", "no backtest result")); return; }
                ctx.sendJson(200, result.toJson());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
        }
    }
}
