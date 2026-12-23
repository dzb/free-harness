package com.jujin.harness.app.backtest;
import com.jujin.harness.app.diagnosis.BatchDiagnosisService;
import com.jujin.harness.backtest.report.BacktestLog;
import com.jujin.harness.backtest.report.BacktestResultWriter;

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
 *
 * <p>策略插件经 {@code @SubModule} 声明子模块——freeway 2.0.0 实证子模块 contribute
 * 排空正常（SubModuleContributionTest；1.5.7 曾不排空才改手工 bind，已复验回归）。
 */
@com.jujin.freeway.ioc.annotation.SubModule(com.jujin.harness.strategy.BuiltinStrategyModule.class)
public final class BacktestModule implements ModuleEx {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(BacktestModule.class);

    @Override
    public void bind(Binder b) {

        // 插件注册启动观测（drain 完成后跑——空表 = 装配断裂，第一时间暴露）
        b.contribute(RuntimeHook.class).add("backtest.plugins.check", new RuntimeHook() {
            @Override public void start(Container c) {
                var ids = c.get(StrategyPluginRegistry.class).all().stream()
                    .map(com.jujin.harness.backtest.plugin.StrategyPlugin::id).toList();
                LOG.info("Strategy plugins registered: {}", ids);
                if (ids.isEmpty()) {
                    throw new IllegalStateException("策略插件注册表为空 — @SubModule 装配断裂");
                }
            }
        });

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
        b.bind(com.jujin.harness.app.backtest.MultiBacktestService.class)
            .to(com.jujin.harness.app.backtest.MultiBacktestService.class);
        b.bind(com.jujin.harness.app.backtest.FactorPanelBuildService.class)
            .to(com.jujin.harness.app.backtest.FactorPanelBuildService.class);
        b.bind(ParameterCalibrationService.class).to(ParameterCalibrationService.class);
        b.bind(KLineMarketDataAccess.class).to(KLineMarketDataAccess.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
        // 策略评分筛选（依赖 batch score 文件；随服务绑定注册）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.diagnosis.StrategyScreenAbility.class);
        // 回测能力（agent 工具面）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.backtest.BacktestAbility.class);

        // ── E1 因子 DSL 实验室（注册表 + 生产数据视图 + 校验服务）──────
        b.bind(com.jujin.harness.factor.dsl.FactorDslRegistry.class)
            .to(c -> new com.jujin.harness.factor.dsl.FactorDslRegistry(
                com.jujin.harness.kernel.DataLayout.factorsDir()));
        b.bind(com.jujin.harness.factor.dsl.FactorDslValidationService.class)
            .to(c -> new com.jujin.harness.factor.dsl.FactorDslValidationService(
                c.get(com.jujin.harness.factor.dsl.FactorDslRegistry.class),
                new com.jujin.harness.factor.dsl.MarketFactorDataProvider(
                    c.get(com.jujin.harness.market.store.KLineStore.class),
                    c.get(com.jujin.harness.market.store.FundamentalsStore.class),
                    c.get(com.jujin.harness.market.store.AdjustmentFactorStore.class),
                    () -> c.get(com.jujin.harness.market.service.StockInfoIndex.class)
                        .allCnCodes())));
        b.bind(com.jujin.harness.factor.score.DefaultCustomFactorScorer.class)
            .to(com.jujin.harness.factor.score.DefaultCustomFactorScorer.class);
        b.bind(com.jujin.harness.factor.score.CustomScoringProfileStore.class)
            .to(c -> new com.jujin.harness.factor.score.CustomScoringProfileStore(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("profiles"),
                c.get(com.jujin.harness.factor.dsl.FactorDslRegistry.class)));
        b.bind(com.jujin.harness.factor.score.CustomFactorScorer.class)
            .to(c -> c.get(com.jujin.harness.factor.score.DefaultCustomFactorScorer.class));
        b.bind(com.jujin.harness.strategy.spec.StrategyRegistry.class)
            .to(c -> new com.jujin.harness.strategy.spec.StrategyRegistry(
                com.jujin.harness.kernel.DataLayout.strategiesDir(),
                c.get(com.jujin.harness.backtest.plugin.StrategyPluginRegistry.class),
                c.get(com.jujin.harness.factor.score.CustomScoringProfileStore.class),
                c.get(com.jujin.harness.factor.dsl.FactorDslRegistry.class)));
        b.bind(com.jujin.harness.factor.panel.CustomFactorPanelStore.class)
            .to(c -> new com.jujin.harness.factor.panel.CustomFactorPanelStore(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("values").resolve("panels"),
                c.get(com.jujin.harness.factor.dsl.FactorDslRegistry.class),
                () -> com.jujin.harness.kernel.FactorPanelRevision.current(
                    com.jujin.harness.kernel.DataLayout.runtimeDir())));
        b.bind(com.jujin.harness.factor.run.DefaultFactorRunService.class)
            .to(c -> new com.jujin.harness.factor.run.DefaultFactorRunService(
                c.get(com.jujin.harness.factor.dsl.FactorDslRegistry.class),
                new com.jujin.harness.factor.dsl.MarketFactorDataProvider(
                    c.get(com.jujin.harness.market.store.KLineStore.class),
                    c.get(com.jujin.harness.market.store.FundamentalsStore.class),
                    c.get(com.jujin.harness.market.store.AdjustmentFactorStore.class),
                    () -> c.get(com.jujin.harness.market.service.StockInfoIndex.class)
                        .allCnCodes()),
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("values")));
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.factor.FactorLabAbility.class);
        b.bind(com.jujin.harness.app.factor.CustomScreenService.class)
            .to(c -> new com.jujin.harness.app.factor.DefaultCustomScreenService(
                c.get(com.jujin.harness.factor.score.CustomScoringProfileStore.class),
                c.get(BatchScoreEngine.class),
                c.get(com.jujin.harness.factor.score.DefaultCustomFactorScorer.class),
                c.get(com.jujin.harness.factor.panel.CustomFactorPanelStore.class)));
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.factor.FactorRunAbility.class);

        // ── 路由：批量评分 ───────────────────────────────────
        var routes = b.contribute(Route.class);
        routes.add(Route.post("/api/batch/run", BatchScoringHandlers.BatchRun.class));
        routes.add(Route.get("/api/batch/status", BatchScoringHandlers.BatchStatus.class));
        routes.add(Route.delete("/api/batch", BatchScoringHandlers.BatchStop.class));
        routes.add(Route.get("/api/batch/recommendations", BatchScoringHandlers.BatchRecommendations.class));

        // ── 路由：回测 / job / 标定 ──────────────────────────
        routes.add(Route.post("/api/backtest/run", BacktestHandlers.BacktestRun.class));
        routes.add(Route.get("/api/backtest/latest", BacktestHandlers.BacktestLatest.class));
        routes.add(Route.post("/api/backtest/jobs", BacktestHandlers.BacktestJobSubmit.class));
        routes.add(Route.get("/api/backtest/jobs", BacktestHandlers.BacktestJobList.class));
        routes.add(Route.get("/api/backtest/jobs/{id}", BacktestHandlers.BacktestJobStatus.class));
        routes.add(Route.delete("/api/backtest/jobs/{id}", BacktestHandlers.BacktestJobCancel.class));
        routes.add(Route.post("/api/backtest/multi",
            com.jujin.harness.app.backtest.handler.MultiBacktestHandlers.Submit.class));
        routes.add(Route.get("/api/backtest/multi/{id}",
            com.jujin.harness.app.backtest.handler.MultiBacktestHandlers.Status.class));
        routes.add(Route.post("/api/admin/factor-panel/build",
            com.jujin.harness.app.backtest.handler.FactorPanelHandlers.Build.class));
        routes.add(Route.get("/api/admin/factor-panel/build/progress",
            com.jujin.harness.app.backtest.handler.FactorPanelHandlers.Progress.class));
        routes.add(Route.get("/api/admin/factor-panel/status",
            com.jujin.harness.app.backtest.handler.FactorPanelHandlers.Status.class));
        routes.add(Route.post("/api/admin/factor-panel/invalidate",
            com.jujin.harness.app.backtest.handler.FactorPanelHandlers.Invalidate.class));
        routes.add(Route.post("/api/admin/factor-panel/cleanup",
            com.jujin.harness.app.backtest.handler.FactorPanelHandlers.Cleanup.class));
        // E5c-3 DSL 生命周期管理面（静态段先于 /{id} 注册；不新增 chat 工具）
        routes.add(Route.get("/api/factors/purge/preview",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.PurgePreview.class));
        routes.add(Route.post("/api/factors/purge",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Purge.class));
        routes.add(Route.post("/api/factors/gc",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Gc.class));
        routes.add(Route.get("/api/factors",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.ListFactors.class));
        routes.add(Route.post("/api/factors",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.CreateFactor.class));
        routes.add(Route.get("/api/factors/{id}",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.GetFactor.class));
        routes.add(Route.get("/api/factors/{id}/usage",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Usage.class));
        routes.add(Route.get("/api/factors/{id}/validation",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.ValidationReport.class));
        routes.add(Route.post("/api/factors/{id}/versions",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.CreateVersion.class));
        routes.add(Route.post("/api/factors/{id}/validate",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Validate.class));
        routes.add(Route.post("/api/factors/{id}/publish",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Publish.class));
        routes.add(Route.post("/api/factors/{id}/deprecate",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Deprecate.class));
        routes.add(Route.post("/api/factors/{id}/restore",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Restore.class));
        routes.add(Route.post("/api/factors/{id}/disable",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Disable.class));
        routes.add(Route.post("/api/factors/{id}/retire",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.Retire.class));
        routes.add(Route.delete("/api/factors/{id}/draft",
            com.jujin.harness.app.factor.FactorLifecycleHandlers.DeleteDraft.class));
        // E6 StrategySpec 管理面（AdminAuth.requireStrict；不新增 chat 工具）
        routes.add(Route.get("/api/strategies",
            com.jujin.harness.app.factor.StrategyHandlers.ListStrategies.class));
        routes.add(Route.post("/api/strategies",
            com.jujin.harness.app.factor.StrategyHandlers.CreateStrategy.class));
        // 静态段 gc 先于 /{id}
        routes.add(Route.get("/api/strategies/gc/preview",
            com.jujin.harness.app.factor.StrategyHandlers.GcPreview.class));
        routes.add(Route.post("/api/strategies/gc",
            com.jujin.harness.app.factor.StrategyHandlers.Gc.class));
        routes.add(Route.get("/api/strategies/{id}",
            com.jujin.harness.app.factor.StrategyHandlers.GetStrategy.class));
        routes.add(Route.put("/api/strategies/{id}",
            com.jujin.harness.app.factor.StrategyHandlers.UpdateStrategy.class));
        routes.add(Route.delete("/api/strategies/{id}",
            com.jujin.harness.app.factor.StrategyHandlers.DeleteStrategy.class));
        routes.add(Route.post("/api/strategies/{id}/versions",
            com.jujin.harness.app.factor.StrategyHandlers.CreateVersion.class));
        routes.add(Route.post("/api/strategies/{id}/publish",
            com.jujin.harness.app.factor.StrategyHandlers.PublishVersion.class));
        routes.add(Route.post("/api/strategies/{id}/retire",
            com.jujin.harness.app.factor.StrategyHandlers.RetireVersion.class));
        routes.add(Route.post("/api/backtest/calibrate", BacktestHandlers.BacktestCalibrate.class));
        routes.add(Route.get("/api/backtest/calibrate", BacktestHandlers.BacktestCalibrateList.class));
        routes.add(Route.get("/api/calibration/proposals", BacktestHandlers.CalibrationProposalsList.class));
        routes.add(Route.post("/api/calibration/proposals/{id}/decide",
            BacktestHandlers.CalibrationProposalDecide.class));

        // E3 自定义画像/因子筛选
        routes.add(Route.post("/api/factors/profiles",
            com.jujin.harness.app.factor.FactorProfileHandlers.Create.class));
        routes.add(Route.get("/api/factors/profiles",
            com.jujin.harness.app.factor.FactorProfileHandlers.ListAll.class));
        routes.add(Route.get("/api/factors/profiles/{id}",
            com.jujin.harness.app.factor.FactorProfileHandlers.Get.class));
        routes.add(Route.put("/api/factors/profiles/{id}",
            com.jujin.harness.app.factor.FactorProfileHandlers.Update.class));
        routes.add(Route.delete("/api/factors/profiles/{id}",
            com.jujin.harness.app.factor.FactorProfileHandlers.Delete.class));
        routes.add(Route.get("/api/screen/factor",
            com.jujin.harness.app.factor.FactorProfileHandlers.ScreenFactor.class));

        // 回测事件 → 交易日志（按日净值）
        b.contribute(RuntimeHook.class).add("analysis.backtest.log", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(EventBus.class).subscribeEvent(BacktestEvent.DailyClosed.class, event ->
                    BacktestLog.daily(event.date(), event.record().nav(),
                        event.benchmarkNav(), event.record().positions().size(),
                        event.record().cash()));
            }
        });

        // 因子面板清理（默认开启后的运维底线）：启动异步跑一次 —
        // 旧公式版本目录、旧修订目录、超过 factor.panel.maxBytes 的最旧日期
        b.contribute(RuntimeHook.class).add("backtest.factor-panel.cleanup", new RuntimeHook() {
            @Override public void start(Container c) {
                Thread.ofVirtual().name("factor-panel-cleanup").start(() -> {
                    try {
                        // 启动 warmup/采集在跑时等它结束（清理会跳过忙态）；最多等 10 分钟
                        com.jujin.harness.kernel.DbActivityGuard.awaitCollectionIdle(
                            java.time.Duration.ofMinutes(10));
                        com.jujin.harness.kernel.DbActivityGuard.awaitBacktestIdle(
                            java.time.Duration.ofMinutes(10));
                        long maxBytes = Long.getLong("factor.panel.maxBytes",
                            5L * 1024 * 1024 * 1024);
                        try {
                            c.get(BatchFactorPipeline.class).cleanupPanels(maxBytes);
                        } catch (Exception e) {
                            LOG.warn("Factor panel cleanup failed: {}", e.getMessage());
                        }
                        try {
                            if (com.jujin.harness.app.ops.MaintenanceGuard.active()) {
                                LOG.info("Custom factor panel cleanup skipped: 系统维护中（{}）",
                                    com.jujin.harness.app.ops.MaintenanceGuard.reason());
                                return;
                            }
                            long customMax = com.jujin.harness.factor.panel
                                .CustomFactorPanelStore.configuredMaxBytes();
                            var res = c.get(com.jujin.harness.factor.panel.CustomFactorPanelStore.class)
                                .cleanup(customMax);
                            LOG.info("Custom factor panel cleanup: freedBytes={} keptBytes={} "
                                + "removedFiles={} staleTempsRemoved={} skipped={}",
                                res.get("freedBytes"), res.get("keptBytes"),
                                res.get("removedFiles"), res.get("staleTempsRemoved"),
                                res.get("skipped"));
                        } catch (Exception ce) {
                            LOG.warn("Custom factor panel cleanup failed: {}", ce.getMessage());
                        }
                    } catch (Exception e) {
                        LOG.warn("Factor panel cleanup wait failed: {}", e.getMessage());
                    }
                });
            }
        });
    }
}
