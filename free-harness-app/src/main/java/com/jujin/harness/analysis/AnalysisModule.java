package com.jujin.harness.analysis;
import com.jujin.harness.market.store.InvalidationTracker;

import com.jujin.harness.analysis.handler.*;
import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.persona.*;
import com.jujin.harness.diagnosis.persona.AnalystFundamentals;
import com.jujin.harness.diagnosis.persona.AnalystHotMoney;
import com.jujin.harness.diagnosis.persona.AnalystLockup;
import com.jujin.harness.diagnosis.persona.AnalystTechnical;
import com.jujin.harness.diagnosis.persona.AnalystNews;
import com.jujin.harness.diagnosis.persona.AnalystPolicy;
import com.jujin.harness.diagnosis.persona.AnalystSentiment;
import com.jujin.harness.diagnosis.persona.AssumptionExtractor;
import com.jujin.harness.diagnosis.persona.CatalystHunter;
import com.jujin.harness.diagnosis.dag.CompletenessGate;
import com.jujin.harness.diagnosis.dag.DiagnosisInterceptor;
import com.jujin.harness.diagnosis.dag.KEY;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.debate.*;
import com.jujin.harness.diagnosis.debate.DebateBullBear;
import com.jujin.harness.diagnosis.debate.DebateNeutral;
import com.jujin.harness.diagnosis.debate.DebateRisk;
import com.jujin.harness.diagnosis.debate.BiasHunter;
import com.jujin.harness.diagnosis.DiagnosisFreshness;
import com.jujin.harness.diagnosis.DiagnosisReplayService;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.LlmClientDefault;
import com.jujin.harness.diagnosis.manager.ResearchManager;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.prompt.SearchRouter;
import com.jujin.harness.diagnosis.QualityGateService;
import com.jujin.harness.diagnosis.store.DiagnosisStoreV2;
import com.jujin.harness.strategy.BuiltinStrategyModule;
import com.jujin.freeway.flow.FlowInterceptor;
import com.jujin.freeway.flow.TaskHandler;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import java.util.function.Function;

public final class AnalysisModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // ── IoC bindings (always available, no LLM dependency) ─
        // 策略插件委托（BuiltinStrategyModule）与评分/回测引擎绑定在 BacktestModule。
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        // 评分/回测/组合/数据包的绑定已拆至 BacktestModule / PortfolioModule / OpsModule

        // ═══════════════════════════════════════════════════════
        // Routes — always available (no LLM dependency)
        // ═══════════════════════════════════════════════════════

        // 运维/账户/回测路由在 OpsModule / PortfolioModule / BacktestModule；
        // 本模块只提供诊断编排面（下方 LLM-dependent routes）。

        // LLM-dependent endpoints are always bound — each handler answers 503
        // per-request via LlmReadiness (full AppConfig cascade, incl. CLI/profile
        // tiers invisible to bind-time checks). No bind-time gate by design.

        // ═══════════════════════════════════════════════════════
        // LLM-dependent IoC bindings
        // ═══════════════════════════════════════════════════════

        // Diagnosis pipeline sub-components (field-injected into AnalyseGraph)
        b.bind(AnalystTechnical.class).to(AnalystTechnical.class);
        b.bind(AnalystFundamentals.class).to(AnalystFundamentals.class);
        b.bind(AnalystSentiment.class).to(AnalystSentiment.class);
        b.bind(AnalystNews.class).to(AnalystNews.class);
        b.bind(AnalystPolicy.class).to(AnalystPolicy.class);
        b.bind(AnalystLockup.class).to(AnalystLockup.class);
        b.bind(AnalystHotMoney.class).to(AnalystHotMoney.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        b.bind(com.jujin.harness.agent.runner.ReviewPolicy.class)
            .to(com.jujin.harness.diagnosis.runner.LlmReviewPolicy.class);
        b.bind(com.jujin.harness.diagnosis.experience.ExperienceLoop.class)
            .to(com.jujin.harness.diagnosis.experience.ExperienceLoop.class);
        b.bind(com.jujin.harness.diagnosis.experience.AgentHeartbeat.class)
            .to(com.jujin.harness.diagnosis.experience.AgentHeartbeat.class);
        // 诊断历史 FTS 派生索引（文件为真源，可重建）
        b.bind(com.jujin.harness.diagnosis.store.DiagnosisSearchIndex.class)
            .to(com.jujin.harness.diagnosis.store.DiagnosisSearchIndex.class);
        // 诊断闭环（路线 B 阶段 3）：失效条件→验证单 + 价格型自动预警
        b.bind(com.jujin.harness.diagnosis.DiagnosisCloser.class).to(c ->
            new com.jujin.harness.diagnosis.DiagnosisCloser(
                c.get(com.jujin.harness.market.store.InvalidationTracker.class),
                c.get(com.jujin.harness.market.service.AlertService.class)));
        // 诊断历史能力（驻 analyst——依赖 DiagnosisStoreV2，data 不依赖 analyst）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.diagnosis.store.DiagnosisHistoryAbility.class);
        // 分析型能力（阶段 1）——7 个角色分析师接入能力池；编排能力（阶段 2）——ask_analyst 门面
        var analysisAbilities = b.contribute(com.jujin.harness.agent.ability.AnalysisAbility.class);
        analysisAbilities.addDeferred("analyst-market",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystTechnical.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst-fundamentals",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystFundamentals.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst-sentiment",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystSentiment.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst-news",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystNews.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst-policy",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystPolicy.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst-lockup",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystLockup.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst-hot_money",
            c -> new com.jujin.harness.diagnosis.persona.AnalystAnalysisAdapter(
                c.get(AnalystHotMoney.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.diagnosis.ability.ResearchOrchestrationAbility.class);
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(BiasHunter.class).to(BiasHunter.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(QualityGateService.class).to(QualityGateService.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(AnalyseGraph.class).to(AnalyseGraph.class);
        // 诊断执行流水线（指纹→缓存→守卫→分派→落账本 的唯一实现）
        b.bind(com.jujin.harness.analysis.DiagnosisRunService.class)
            .to(com.jujin.harness.analysis.DiagnosisRunService.class);
        // PM 编排诊断（不跑 DAG 的第二种执行策略；对话诊股走这条路）
        b.bind(com.jujin.harness.diagnosis.PmLoopDiagnosis.class)
            .to(com.jujin.harness.diagnosis.PmLoopDiagnosis.class);

        // ── Flow plane: interceptor + named task handlers (@name resolution) ──
        // The diagnosis graph references handlers by id ("@core:collect" etc.);
        // the engine resolves them via container.get(TaskHandler.class, id),
        // so every graph task id is bound here. Provider lambdas resolve
        // collaborators at realization, keeping declaration order irrelevant.
        // Handler bodies stay in AnalyseGraph / their owner services — this
        // block only names them.
        b.contribute(FlowInterceptor.class).addDeferred(DiagnosisInterceptor.class);
        task(b, "core:collect", c -> (ctx, node) -> c.get(AnalyseGraph.class).collectData(ctx, node));
        task(b, "core:quality_gate", c -> (ctx, node) -> c.get(AnalyseGraph.class).qualityGate(ctx, node));
        task(b, "core:assumptions", c -> (ctx, node) -> c.get(AssumptionExtractor.class).extract(ctx));
        task(b, "core:manager", c -> (ctx, node) -> c.get(ResearchManager.class).synthesize(ctx));
        task(b, "core:catalyst", c -> (ctx, node) -> c.get(CatalystHunter.class).hunt(ctx));
        task(b, "core:plan", c -> (ctx, node) -> c.get(AnalyseGraph.class).makePlan(ctx, node));
        task(b, "core:trader", c -> (ctx, node) -> c.get(AnalyseGraph.class).trade(ctx, node));
        task(b, "core:completeness", c -> (ctx, node) -> c.get(CompletenessGate.class).check(ctx));
        task(b, "core:pm", c -> (ctx, node) -> c.get(AnalyseGraph.class).finalDecide(ctx, node));
        task(b, "core:neutral_debate",
            c -> (ctx, node) -> c.get(DebateNeutral.class).evaluate(ctx, PipelineContract.debateRoundsOf(ctx)));
        // Pass the ACTUAL rounds for this run: in light mode no debate has happened,
        // so the observer must not be told to review one.
        task(b, "core:observer",
            c -> (ctx, node) -> c.get(BiasHunter.class).observe(ctx,
                "light".equals(ctx.getAs(KEY.MODE)) ? 0 : PipelineContract.debateRoundsOf(ctx)));
        task(b, "analyst_technical", c -> (ctx, node) -> c.get(AnalystTechnical.class).analyze(ctx));
        task(b, "analyst_fundamentals", c -> (ctx, node) -> c.get(AnalystFundamentals.class).analyze(ctx));
        task(b, "analyst_sentiment", c -> (ctx, node) -> c.get(AnalystSentiment.class).analyze(ctx));
        task(b, "analyst_news", c -> (ctx, node) -> c.get(AnalystNews.class).analyze(ctx));
        task(b, "analyst_policy", c -> (ctx, node) -> c.get(AnalystPolicy.class).analyze(ctx));
        task(b, "analyst_lockup", c -> (ctx, node) -> c.get(AnalystLockup.class).analyze(ctx));
        task(b, "analyst_hot_money", c -> (ctx, node) -> c.get(AnalystHotMoney.class).analyze(ctx));
        for (int r = 0; r < PipelineContract.DEBATE_ROUNDS_MAX; r++) {
            final int round = r;
            task(b, "debate_bull_" + round,
                c -> (ctx, node) -> c.get(DebateBullBear.class).runDebateRound("bull", round, ctx));
            task(b, "debate_bear_" + round,
                c -> (ctx, node) -> c.get(DebateBullBear.class).runDebateRound("bear", round, ctx));
        }
        // One call per round produces all three stances (was 3 calls per round).
        for (int r = 0; r < PipelineContract.RISK_ROUNDS; r++) {
            final int round = r;
            task(b, "risk_round_" + round,
                c -> (ctx, node) -> c.get(DebateRisk.class).runAllStances(round, ctx));
        }
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
        // LLM availability gate (runtime @Value — always bound, handlers answer 503)
        b.bind(LlmReadiness.class).to(LlmReadiness.class);
        // LLM client bindings (fast / deep / thinking)
        b.bind(LlmClient.class).id("fast").to(LlmClientDefault.FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(LlmClientDefault.DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(LlmClientDefault.ThinkingLlmClient.class);

        // ═══════════════════════════════════════════════════════
        // LLM-dependent routes
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // DAG（需要 AnalyseGraph）
        r.add(Route.get("/api/dag", DiagnosisHandlers.Dag.class));

        // LLM 就绪探针
        r.add(Route.get("/api/analysis/health", SystemHandlers.Health.class));

        // Diagnosis — CN
        r.add(Route.get("/api/analysis/{code}", CnDiagnosisHandlers.Diagnose.class));
        r.add(Route.get("/api/analysis/{code}/stream", CnDiagnosisHandlers.DiagnoseStream.class));
        r.add(Route.get("/api/analysis/{code}/latest", CnDiagnosisHandlers.GetLatestDiagnosis.class));
        r.add(Route.post("/api/analysis/batch/status", CnDiagnosisHandlers.BatchDiagnosisStatus.class));
        r.add(Route.get("/api/analysis/{code}/trend", CnTrendHandlers.Trend.class));
        r.add(Route.get("/api/analysis/{code}/report", ReportHandlers.Report.class));
        r.add(Route.post("/api/analysis/{code}/rerun", DiagnosisHandlers.ReRun.class));

        // Batch diagnosis / Compare
        r.add(Route.get("/api/analysis/batch/{market}", DiagnosisHandlers.BatchDiagnose.class));
        r.add(Route.get("/api/compare", CompareHandlers.Compare.class));

        // 组合成交（需要 AnalyseGraph 出交易计划）

        // DataFeed 观测

        // ── LLM health check (aggregated at /healthz) ────────
        // 审计 2026-11-18 P2-2：此前无条件 ok()——LLM 未配置时 /healthz 依旧全绿。
        // addDeferred 工厂取容器内 LlmReadiness（与 handler 503 门同一个实例，
        // 口径永不打架），check 时实时判 ready。
        b.contribute(com.jujin.freeway.http.filter.HealthCheck.class).addDeferred("llm", c -> {
            var readiness = c.get(LlmReadiness.class);
            return () -> readiness.ready()
                ? com.jujin.freeway.http.HealthResult.ok()
                : com.jujin.freeway.http.HealthResult.unhealthy(
                    "LLM_API_KEY 未配置——诊断/批量/回测不可用（配置见 docs/configuration.md）");
        });

    }

    /** Binds one named graph task; ids mirror the task names in graphs/stock-diagnosis.json. */
    private static void task(Binder b, String id, Function<Container, TaskHandler> factory) {
        b.bind(TaskHandler.class).to(factory).id(id);
    }
}
