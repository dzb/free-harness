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
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map;
import com.jujin.harness.analysis.BacktestJobService;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.analysis.WeightCalibrationService;
import static com.jujin.harness.market.DataUtils.intParam;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;
import static com.jujin.harness.market.DataUtils.errorMessage;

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

    /** POST /api/backtest/run — 同步回测（前端兼容入口；内部与 job 同一执行构造）。 */
    public static final class BacktestRun implements RouteHandler {
        private final BacktestJobService jobs;
        private final com.jujin.harness.backtest.BacktestSerializer serializer;
        public BacktestRun(@Inject BacktestJobService jobs,
                           @Inject com.jujin.harness.backtest.BacktestSerializer serializer) {
            this.jobs = jobs; this.serializer = serializer;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!BacktestGuard.begin()) {
                ctx.sendJson(409, Map.of("error", "回测已在运行中 — 组合回测串行执行，请等待完成"));
                return;
            }
            try {
                var result = jobs.execute(params(ctx));
                serializer.persist(result);
                ctx.sendJson(200, result.toJson());
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            } finally {
                BacktestGuard.end();
            }
        }
    }

    /** 同步/异步两端共用的 query → 参数映射。 */
    private static Map<String, Object> params(HttpContext ctx) {
        var p = new java.util.LinkedHashMap<String, Object>();
        for (String k : List.of("strategy", "start", "end", "capital", "warmupDays",
                "trailingStop", "reentryConfirmDays", "bearExitConfirmDays",
                "heldDailyScoring", "weeklyTrendConfirm", "baseLots", "addProfit",
                "addInterval", "addMax", "firstAddPct", "stopLoss", "trailing",
                "trailingExit", "fullExitBelow", "wideStop")) {
            String v = ctx.queryParam(k).orElse(null);
            if (v != null) p.put(k, v);
        }
        return p;
    }

    /** POST /api/backtest/jobs — 提交回测 job（202+jobId；body JSON 同 query 参数语义）。 */
    public static final class BacktestJobSubmit implements RouteHandler {
        private final BacktestJobService jobs;
        public BacktestJobSubmit(@Inject BacktestJobService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            var p = new java.util.LinkedHashMap<String, Object>();
            if (body != null) for (String k : body.keySet()) p.put(k, body.get(k));
            try {
                var job = jobs.submit(p);
                ctx.sendJson(202, job.toJson());
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** GET /api/backtest/jobs — 最近 job 列表。 */
    public static final class BacktestJobList implements RouteHandler {
        private final BacktestJobService jobs;
        public BacktestJobList(@Inject BacktestJobService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, Map.of("jobs", jobs.list().stream()
                .map(BacktestJobService.Job::toJson).toList()));
        }
    }

    /** GET /api/backtest/jobs/{id} — 单个 job 状态/结果。 */
    public static final class BacktestJobStatus implements RouteHandler {
        private final BacktestJobService jobs;
        public BacktestJobStatus(@Inject BacktestJobService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var job = jobs.get(id);
            if (job.isEmpty()) ctx.sendJson(404, Map.of("error", "job not found: " + id));
            else ctx.sendJson(200, job.get().toJson());
        }
    }

    /** DELETE /api/backtest/jobs/{id} — 取消（仅 queued 可取消；running 无中断点）。 */
    public static final class BacktestJobCancel implements RouteHandler {
        private final BacktestJobService jobs;
        public BacktestJobCancel(@Inject BacktestJobService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = pathVar(ctx, "id");
            try {
                if (jobs.cancel(id)) ctx.sendJson(200, Map.of("cancelled", true));
                else ctx.sendJson(409, Map.of("error",
                    "job 不存在、已完成或正在运行（running 引擎无中断点，不可取消）"));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** POST /api/backtest/calibrate — 网格标定（同步长任务：后台线程执行，立即返回 202+id）。 */
    public static final class BacktestCalibrate implements RouteHandler {
        private final WeightCalibrationService calib;
        public BacktestCalibrate(@Inject WeightCalibrationService calib) { this.calib = calib; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            if (body == null) { ctx.sendJson(400, Map.of("error", "JSON body required")); return; }
            try {
                String id = calib.submitAsync(
                    body.getString("strategy") != null ? body.getString("strategy") : "value",
                    body.getString("start") != null ? body.getString("start") : "2025-01-01",
                    body.getString("end") != null ? body.getString("end") : LocalDate.now().toString(),
                    body.get("capital") instanceof Number n ? n.doubleValue() : 1_000_000,
                    gridOf(body));
                ctx.sendJson(202, Map.of("submitted", true, "id", id));
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (IllegalArgumentException bad) {
                ctx.sendJson(400, Map.of("error", bad.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
        @SuppressWarnings("unchecked")
        private static Map<String, List<String>> gridOf(JsonObject body) {
            var grid = new LinkedHashMap<String, List<String>>();
            Object g = body.get("grid");
            if (g instanceof JsonObject go) {
                for (String k : go.keySet()) {
                    if (go.get(k) instanceof com.jujin.freeway.commons.json.JsonArray arr) {
                        var vals = new ArrayList<String>();
                        for (int i = 0; i < arr.size(); i++) vals.add(arr.getString(i));
                        grid.put(k, vals);
                    }
                }
            }
            return grid;
        }
    }

    /** GET /api/backtest/calibrate — 已落盘的标定报告 id 列表。 */
    public static final class BacktestCalibrateList implements RouteHandler {
        private final WeightCalibrationService calib;
        public BacktestCalibrateList(@Inject WeightCalibrationService calib) { this.calib = calib; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, Map.of("running", calib.isRunning(),
                "reports", calib.listReports()));
        }
    }

    /** GET /api/backtest/calibrate/{id} — 单份标定报告（内存或磁盘回读）。 */
    public static final class BacktestCalibrateReport implements RouteHandler {
        private final WeightCalibrationService calib;
        public BacktestCalibrateReport(@Inject WeightCalibrationService calib) { this.calib = calib; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var report = calib.getReport(id);
            if (report.isEmpty()) ctx.sendJson(404, Map.of("error", "report not found: " + id));
            else ctx.sendJson(200, report.get().toJson());
        }
    }

    /** POST /api/admin/export-datapack — 导出公共数据 zip。 */
    public static final class DataPackExport implements RouteHandler {
        private final com.jujin.harness.analysis.DataPackService svc;
        public DataPackExport(@Inject com.jujin.harness.analysis.DataPackService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var pack = svc.export();
                ctx.sendJson(200, Map.of("exported", true, "path", pack.toString(),
                    "sizeBytes", java.nio.file.Files.size(pack)));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** POST /api/admin/import-datapack — 导入 data-pack zip（body: {path: "..."}）。 */
    public static final class DataPackImport implements RouteHandler {
        private final com.jujin.harness.analysis.DataPackService svc;
        public DataPackImport(@Inject com.jujin.harness.analysis.DataPackService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String path = body != null ? body.getString("path") : null;
            if (path == null || path.isBlank()) {
                ctx.sendJson(400, Map.of("error", "path required")); return;
            }
            try {
                var backup = svc.importPack(java.nio.file.Path.of(path));
                ctx.sendJson(200, Map.of("imported", true, "backupDir", backup.toString()));
            } catch (IllegalArgumentException | SecurityException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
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
