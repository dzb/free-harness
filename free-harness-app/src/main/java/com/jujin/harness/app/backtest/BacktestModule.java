package com.jujin.harness.app.backtest;
import com.jujin.harness.app.diagnosis.BatchDiagnosisService;
import com.jujin.harness.backtest.report.BacktestLog;
import com.jujin.harness.backtest.report.BacktestResultWriter;

import com.jujin.harness.app.diagnosis.handler.DiagnosisReplayHandlers;
import com.jujin.harness.app.backtest.handler.BacktestHandlers;
import com.jujin.harness.app.backtest.handler.BatchScoringHandlers;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestEvent;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.RecommendationService;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.event.EventBus;

/**
 * 回测与批量评分域 — 从 {@link DiagnosisModule} 拆出的独立装配单元（2026-11-08 基石版）。
 *
 * <p>职责：策略插件宿主、因子/评分引擎、回测引擎与 Job 服务、权重标定、批量评分服务，
 * 以及 {@code /api/batch/*} 与 {@code /api/backtest/*} 路由面。
 *
 * <p>为什么单独成模块：这些绑定与路由不依赖 LLM/DAG（诊断编排），塞在 DiagnosisModule
 * 里会让该模块同时承载两套互不相干的关注点（339 行 / 61 路由）。拆出后
 * DiagnosisModule 只留诊断编排与 LLM 面。
 */
public final class BacktestModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // ── 策略插件（显式委托；不能用 @SubModule——freeway 1.5.7 子模块的
        //    b.contribute(...) 不排空，registry 会注入空表）──────────
        new com.jujin.harness.strategy.BuiltinStrategyModule().bind(b);

        // ── 评分 / 回测引擎 ───────────────────────────────────
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        b.bind(FactorEngine.class).to(FactorEngine.class);
        b.bind(BatchFactorPipeline.class).to(BatchFactorPipeline.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.class);
        b.bind(StrategyPluginRegistry.class).to(StrategyPluginRegistry.class);
        b.bind(BacktestResultWriter.class).to(BacktestResultWriter.class);
        b.bind(BacktestRunService.class).to(BacktestRunService.class);
        b.bind(ParameterCalibrationService.class).to(ParameterCalibrationService.class);
        b.bind(KLineMarketDataAccess.class).to(KLineMarketDataAccess.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
        // 回测能力（agent 工具面）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.backtest.BacktestAbility.class);

        // ── 路由：批量评分 ───────────────────────────────────
        var routes = b.contribute(Route.class);
        routes.add(Route.post("/api/batch/run", BatchScoringHandlers.BatchRun.class));
        routes.add(Route.get("/api/batch/status", BatchScoringHandlers.BatchStatus.class));
        routes.add(Route.get("/api/batch/scores", BatchScoringHandlers.BatchScores.class));
        routes.add(Route.delete("/api/batch", BatchScoringHandlers.BatchStop.class));
        routes.add(Route.get("/api/batch/recommendations", BatchScoringHandlers.BatchRecommendations.class));

        // ── 路由：回测 / job / 标定 ──────────────────────────
        routes.add(Route.post("/api/backtest/run", BacktestHandlers.BacktestRun.class));
        routes.add(Route.get("/api/backtest/latest", BacktestHandlers.BacktestLatest.class));
        routes.add(Route.post("/api/backtest/jobs", BacktestHandlers.BacktestJobSubmit.class));
        routes.add(Route.get("/api/backtest/jobs", BacktestHandlers.BacktestJobList.class));
        routes.add(Route.get("/api/backtest/jobs/{id}", BacktestHandlers.BacktestJobStatus.class));
        routes.add(Route.delete("/api/backtest/jobs/{id}", BacktestHandlers.BacktestJobCancel.class));
        routes.add(Route.post("/api/backtest/calibrate", BacktestHandlers.BacktestCalibrate.class));
        routes.add(Route.get("/api/backtest/calibrate", BacktestHandlers.BacktestCalibrateList.class));
        routes.add(Route.get("/api/backtest/calibrate/{id}", BacktestHandlers.BacktestCalibrateReport.class));
        routes.add(Route.get("/api/calibration/proposals", BacktestHandlers.CalibrationProposalsList.class));
        routes.add(Route.post("/api/calibration/proposals/{id}/decide",
            BacktestHandlers.CalibrationProposalDecide.class));
        routes.add(Route.get("/api/backtest/{code}", DiagnosisReplayHandlers.Backtest.class));
        routes.add(Route.get("/api/backtest/batch/{market}", DiagnosisReplayHandlers.BatchBacktest.class));
        routes.add(Route.get("/api/backtest/batch/{market}/csv", DiagnosisReplayHandlers.BatchBacktestCsv.class));

        // 回测事件 → 交易日志（按日净值）
        b.contribute(RuntimeHook.class).add("analysis.backtest.log", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(EventBus.class).subscribeEvent(BacktestEvent.DailyClosed.class, event ->
                    BacktestLog.daily(event.date(), event.record().nav(),
                        event.benchmarkNav(), event.record().positions().size(),
                        event.record().cash()));
            }
        });
    }
}
