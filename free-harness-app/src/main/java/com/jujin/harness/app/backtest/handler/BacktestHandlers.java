package com.jujin.harness.app.backtest.handler;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.backtest.BacktestRunService;
import com.jujin.harness.app.backtest.ParameterCalibrationService;
import com.jujin.harness.backtest.guard.BacktestGuard;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 组合回测路由（回测 job / 标定，BacktestModule）。
 */
public final class BacktestHandlers {

    private BacktestHandlers() {}

    // ── 标定提案审批（前端 agent 化 F2：C3 安全栏的 web 落地）─────────

    /** GET /api/calibration/proposals[?status=proposed] — 提案列表（新→旧）。 */
    public static final class CalibrationProposalsList implements RouteHandler {
        private final com.jujin.harness.market.store.CalibrationProposalStore store;
        public CalibrationProposalsList(
                @Inject com.jujin.harness.market.store.CalibrationProposalStore store) {
            this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String status = queryParam(ctx, "status");
            var list = status != null && !status.isBlank()
                ? store.listByStatus(status.strip(), 50)
                : store.listRecent(50);
            ctx.sendJson(200, Map.of("count", list.size(), "proposals", list));
        }
    }

    /** POST /api/calibration/proposals/{id}/decide — 审批裁定（approved|rejected，一次定型）。 */
    public static final class CalibrationProposalDecide implements RouteHandler {
        private final com.jujin.harness.market.store.CalibrationProposalStore store;
        public CalibrationProposalDecide(
                @Inject com.jujin.harness.market.store.CalibrationProposalStore store) {
            this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String decision = body != null ? body.getString("decision") : null;
            String note = body != null ? body.getString("note") : null;
            if (decision == null || !List.of("approved", "rejected").contains(decision)) {
                ctx.sendJson(400, Map.of("error", "decision 必须是 approved|rejected"));
                return;
            }
            boolean ok = store.decide(id, decision, "web", note);
            if (!ok) { ctx.sendJson(409, Map.of("error", "提案不存在或已裁定（一次定型）")); return; }
            ctx.sendJson(200, store.findById(id).orElse(Map.of()));
        }
    }

    private static double maxDrawdownOf(JsonObject body) {
        double v = body.get("maxDrawdown") instanceof Number n
            ? n.doubleValue()
            : com.jujin.harness.backtest.engine.BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT;
        return v > 1 ? v / 100.0 : v;
    }

    private static Map<String, Object> params(HttpExchange ctx) {
        var p = new java.util.LinkedHashMap<String, Object>();
        for (String k : List.of("strategy", "start", "end", "capital", "warmupDays",
                "trailingStop", "reentryConfirmDays", "bearExitConfirmDays",
                "heldDailyScoring", "weeklyTrendConfirm", "baseLots", "addProfit",
                "addInterval", "addMax", "firstAddPct", "stopLoss", "trailing",
                "trailingExit", "fullExitBelow", "wideStop", "maxDrawdown",
                "profileId", "profileFingerprint", "params", "strategySpecId")) {
            String v = ctx.queryParam(k).orElse(null);
            if (v != null) p.put(k, v);
        }
        return p;
    }

    /** POST /api/backtest/run — 同步回测（前端兼容入口；内部与 job 同一执行构造）。 */
    public static final class BacktestRun implements RouteHandler {
        private final BacktestRunService jobs;
        private final com.jujin.harness.backtest.report.BacktestResultWriter serializer;
        public BacktestRun(@Inject BacktestRunService jobs,
                           @Inject com.jujin.harness.backtest.report.BacktestResultWriter serializer) {
            this.jobs = jobs; this.serializer = serializer;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            // 采集/事件同步进行中时等它结束（最多 5 分钟），不再让 DB 事务把回测拒掉
            if (BacktestGuard.isCollecting()
                    && !BacktestGuard.awaitCollectionIdle(java.time.Duration.ofMinutes(5))) {
                ctx.sendJson(409, Map.of("error",
                    "数据采集进行中 — 请稍后重试", "retryAfter", "30s"));
                return;
            }
            if (!BacktestGuard.begin()) {
                ctx.sendJson(409, Map.of("error", "回测已在运行中 — 组合回测串行执行，请等待完成"));
                return;
            }
            // 维护窗口（DataPack 导入）内拒绝同步回测（2026-11-18-R2 A1）——排空需看到在途
            try {
                var result = com.jujin.harness.app.ops.MaintenanceGuard.withLease(
                    "backtest-sync", () -> jobs.execute(params(ctx)));
                serializer.persist(result);
                ctx.sendJson(200, result.toJson());
            } catch (IllegalArgumentException bad) {
                ctx.sendJson(400, Map.of("error", errorMessage(bad)));
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
                ctx.sendJson(503, Map.of("error", e.getMessage(), "retryAfter", "30s"));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            } finally {
                BacktestGuard.end();
            }
        }
    }

    /** GET /api/backtest/latest — 读取最近回测结果。 */
    public static final class BacktestLatest implements RouteHandler {
        public BacktestLatest() {}
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                // BacktestResultWriter 每次写一份 result_<时间戳>.json — 取目录中最新一份（排除 log.jsonl）
                // 与 BacktestResultWriter 同源（DataLayout 单一真源）——此前硬编码
                // ~/.free-harness 导致 HARNESS_DATA_DIR 重定向时恒 404
                var dir = com.jujin.harness.kernel.DataLayout.outputsDir().resolve("backtest");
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

    /** POST /api/backtest/jobs — 提交回测 job（202+jobId；body JSON 同 query 参数语义）。 */
    public static final class BacktestJobSubmit implements RouteHandler {
        private final BacktestRunService jobs;
        public BacktestJobSubmit(@Inject BacktestRunService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            var p = new java.util.LinkedHashMap<String, Object>();
            if (body != null) for (String k : body.keySet()) p.put(k, body.get(k));
            try {
                var job = jobs.submit(p);
                ctx.sendJson(202, job.toJson());
            } catch (IllegalArgumentException bad) {
                ctx.sendJson(400, Map.of("error", errorMessage(bad)));
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    /** GET /api/backtest/jobs — 最近 job 列表。 */
    public static final class BacktestJobList implements RouteHandler {
        private final BacktestRunService jobs;
        public BacktestJobList(@Inject BacktestRunService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            boolean rankable = "1".equals(queryParam(ctx, "rankable"))
                || "true".equalsIgnoreCase(queryParam(ctx, "rankable"));
            var list = rankable ? jobs.listRankable() : jobs.list();
            ctx.sendJson(200, Map.of("jobs", list.stream()
                .map(BacktestRunService.Job::toJson).toList(),
                "rankableOnly", rankable));
        }
    }

    /** GET /api/backtest/jobs/{id} — 单个 job 状态/结果。 */
    public static final class BacktestJobStatus implements RouteHandler {
        private final BacktestRunService jobs;
        public BacktestJobStatus(@Inject BacktestRunService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            var job = jobs.get(id);
            if (job.isEmpty()) ctx.sendJson(404, Map.of("error", "job not found: " + id));
            else ctx.sendJson(200, job.get().toJson());
        }
    }

    /** DELETE /api/backtest/jobs/{id} — 取消（仅 queued 可取消；running 无中断点）。 */
    public static final class BacktestJobCancel implements RouteHandler {
        private final BacktestRunService jobs;
        public BacktestJobCancel(@Inject BacktestRunService jobs) { this.jobs = jobs; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
        private final ParameterCalibrationService calib;
        public BacktestCalibrate(@Inject ParameterCalibrationService calib) { this.calib = calib; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            if (body == null) { ctx.sendJson(400, Map.of("error", "JSON body required")); return; }
            try {
                String id = calib.submitAsync(
                    body.getString("strategy") != null ? body.getString("strategy") : "value",
                    body.getString("start") != null ? body.getString("start") : "2025-01-01",
                    body.getString("end") != null ? body.getString("end") : com.jujin.harness.market.TimeUtils.nowCn().toString(),
                    body.get("capital") instanceof Number n ? n.doubleValue() : 1_000_000,
                    gridOf(body), maxDrawdownOf(body));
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
        private final ParameterCalibrationService calib;
        public BacktestCalibrateList(@Inject ParameterCalibrationService calib) { this.calib = calib; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, Map.of("running", calib.isRunning(),
                "reports", calib.listReports()));
        }
    }


}
