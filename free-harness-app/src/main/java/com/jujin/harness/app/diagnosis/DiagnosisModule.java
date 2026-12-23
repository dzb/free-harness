package com.jujin.harness.app.diagnosis;
import com.jujin.harness.market.store.InvalidationLedger;
import com.jujin.harness.app.backtest.BacktestModule;
import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.app.diagnosis.handler.BatchDiagnosisHandlers;
import com.jujin.harness.app.diagnosis.handler.CompareHandlers;
import com.jujin.harness.app.diagnosis.handler.DiagnosisHandlers;
import com.jujin.harness.app.diagnosis.handler.ReportHandlers;
import com.jujin.harness.app.ops.OpsModule;
import com.jujin.harness.app.ops.handler.SystemHandlers;
import com.jujin.harness.app.portfolio.PortfolioModule;
import com.jujin.harness.diagnosis.ability.DiagnosisHistoryAbility;
import com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.LlmRuntimeConfig;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.analyst.AnalystFundamentals;
import com.jujin.harness.diagnosis.analyst.AnalystHotMoney;
import com.jujin.harness.diagnosis.analyst.AnalystLockup;
import com.jujin.harness.diagnosis.analyst.AnalystNews;
import com.jujin.harness.diagnosis.analyst.AnalystPolicy;
import com.jujin.harness.diagnosis.analyst.AnalystSentiment;
import com.jujin.harness.diagnosis.analyst.AnalystTechnical;
import com.jujin.harness.diagnosis.node.AssumptionExtractor;
import com.jujin.harness.diagnosis.node.CatalystHunter;
import com.jujin.harness.diagnosis.dag.CompletenessGate;
import com.jujin.harness.diagnosis.dag.DiagnosisInterceptor;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.debate.*;
import com.jujin.harness.diagnosis.debate.DebateBullBear;
import com.jujin.harness.diagnosis.debate.DebateNeutral;
import com.jujin.harness.diagnosis.debate.DebateRisk;
import com.jujin.harness.diagnosis.debate.BiasHunter;
import com.jujin.harness.diagnosis.DiagnosisFingerprint;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.HttpLlmClient;
import com.jujin.harness.diagnosis.manager.ResearchManager;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.search.SearchRouter;
import com.jujin.harness.diagnosis.QualityGateService;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.strategy.BuiltinStrategyModule;
import com.jujin.freeway.flow.FlowInterceptor;
import com.jujin.freeway.flow.TaskHandler;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import java.util.function.Function;

public final class DiagnosisModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // ── IoC bindings (always available, no LLM dependency) ─
        // 策略插件委托（BuiltinStrategyModule）与评分/回测引擎绑定在 BacktestModule。
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(JsonlDiagnosisStore.class).to(JsonlDiagnosisStore.class);
        b.bind(DiagnosisFingerprint.class).to(DiagnosisFingerprint.class);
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

        // Diagnosis pipeline sub-components (field-injected into DiagnosisGraph)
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
        b.bind(com.jujin.harness.diagnosis.DiagnosisClosureService.class).to(c ->
            new com.jujin.harness.diagnosis.DiagnosisClosureService(
                c.get(com.jujin.harness.market.store.InvalidationLedger.class),
                c.get(com.jujin.harness.market.service.AlertService.class)));
        // 研究闭环（thesis + 催化剂日历 + 研究笔记）
        b.bind(com.jujin.harness.diagnosis.store.ThesisStore.class)
            .to(com.jujin.harness.diagnosis.store.ThesisStore.class);
        b.bind(com.jujin.harness.diagnosis.store.ResearchNoteStore.class)
            .to(com.jujin.harness.diagnosis.store.ResearchNoteStore.class);
        b.bind(com.jujin.harness.app.research.ReportStore.class)
            .to(com.jujin.harness.app.research.ReportStore.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.diagnosis.ability.ResearchAbility.class);
        // 研究简报（自选语境 + 诊断 + thesis + 笔记的每日汇总）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.research.BriefAbility.class);
        // 诊断历史能力（驻 analyst——依赖 JsonlDiagnosisStore，data 不依赖 analyst）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.diagnosis.ability.DiagnosisHistoryAbility.class);
        // 主动诊断（run_diagnosis）——只登记在这里，**只进 chat 的 AgentSpec**；
        // PM 编排诊断/analyst 的工具面里没有它（防"自己诊断自己"）。
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(RunDiagnosisAbility.class);
        // 组合型能力：情绪/对比/快照作为组件并入 diagnosis-history 与 diagnosis-run，
        // 不再各自注册为独立 Ability（能力池仍是"领域边界"，不是工具束）。
        b.bind(com.jujin.harness.diagnosis.ability.PortfolioSentimentAbility.class)
            .to(com.jujin.harness.diagnosis.ability.PortfolioSentimentAbility.class);
        b.bind(CompareStocksAbility.class).to(CompareStocksAbility.class);
        b.bind(com.jujin.harness.diagnosis.ability.PulseAbility.class)
            .to(com.jujin.harness.diagnosis.ability.PulseAbility.class);
        // 自选批量分析（batch_analyze 异步 + get_batch_status）——批次台账为容器单例
        b.bind(BatchAnalyzeTracker.class).to(BatchAnalyzeTracker.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(BatchAnalyzeAbility.class);
        // 诊断完成事件流（run_diagnosis 异步 → 完成通知；TUI 轮询 / SSE 广播）
        // SseHub 属 EventStreamModule；只装诊断模块的组合（单测）没有它 → 容忍缺失
        b.bind(DiagnosisEventFeed.class).to(c -> {
            com.jujin.harness.app.web.SseHub hub = null;
            try { hub = c.get(com.jujin.harness.app.web.SseHub.class); } catch (Exception ignored) { }
            return new DiagnosisEventFeed(hub);
        });
        // 后台诊断完成后自动续写发起会话。用 provider 懒取 ChatAgent：ChatAgent 的构造
        // 依赖 AbilityRegistry（会 drain 本模块的 RunDiagnosisAbility），直接构造注入会成环。
        b.bind(DiagnosisChatNotifier.class).to(c -> (sessionId, text) -> {
            try {
                return c.get(com.jujin.harness.app.chat.ChatAgent.class)
                    .appendAsyncDiagnosisMessage(sessionId, text);
            } catch (Exception e) {
                return false;
            }
        });
        // 分析型能力（阶段 1）——7 个角色分析师接入能力池；编排能力（阶段 2）——ask_analyst 门面
        var analysisAbilities = b.contribute(com.jujin.harness.agent.ability.AnalysisAbility.class);
        analysisAbilities.addDeferred("analyst_technical",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
                c.get(AnalystTechnical.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst_fundamentals",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
                c.get(AnalystFundamentals.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst_sentiment",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
                c.get(AnalystSentiment.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst_news",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
                c.get(AnalystNews.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst_policy",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
                c.get(AnalystPolicy.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst_lockup",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
                c.get(AnalystLockup.class), c.get(com.jujin.harness.diagnosis.LlmClient.class, "fast")));
        analysisAbilities.addDeferred("analyst_hot_money",
            c -> new com.jujin.harness.diagnosis.analyst.AnalystAnalysisAdapter(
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

        b.bind(DiagnosisGraph.class).to(DiagnosisGraph.class);
        // 诊断前的确定性因子证据包（宿主算数，LLM 只解释）。BatchScoreEngine 在
        // 不装 BacktestModule 的最小组合（RuntimeHookOrderingTest）里可不出现，缺它
        // 时降级为带 flag 的空证据包，不让诊断层启动失败。
        b.bind(com.jujin.harness.app.diagnosis.AnalysisEvidenceService.class).to(c -> {
            com.jujin.harness.strategy.BatchScoreEngine scorer = null;
            try { scorer = c.get(com.jujin.harness.strategy.BatchScoreEngine.class); }
            catch (RuntimeException missingScoreEngine) { /* degraded pack is flagged below */ }
            com.jujin.freeway.db.Database db = null;
            try { db = c.get(com.jujin.freeway.db.Database.class); }
            catch (RuntimeException missingDatabase) { /* no freshness oracle in minimal subset */ }
            return new com.jujin.harness.app.diagnosis.AnalysisEvidenceService(scorer, db);
        });
        // 诊断执行流水线（指纹→缓存→守卫→分派→落账本 的唯一实现）
        b.bind(com.jujin.harness.app.diagnosis.DiagnosisRunService.class)
            .to(com.jujin.harness.app.diagnosis.DiagnosisRunService.class);
        // PM 编排诊断（不跑 DAG 的第二种执行策略；对话诊股走这条路）
        b.bind(com.jujin.harness.diagnosis.PmLoopDiagnosis.class)
            .to(com.jujin.harness.diagnosis.PmLoopDiagnosis.class);

        // ── Flow plane: interceptor + named task handlers (@name resolution) ──
        // The diagnosis graph references handlers by id ("@core:collect" etc.);
        // the engine resolves them via container.get(TaskHandler.class, id),
        // so every graph task id is bound here. Provider lambdas resolve
        // collaborators at realization, keeping declaration order irrelevant.
        // Handler bodies stay in DiagnosisGraph / their owner services — this
        // block only names them.
        b.contribute(FlowInterceptor.class).addDeferred(DiagnosisInterceptor.class);
        task(b, "core:collect", c -> (ctx, node) -> c.get(DiagnosisGraph.class).collectData(ctx, node));
        task(b, "core:quality_gate", c -> (ctx, node) -> c.get(DiagnosisGraph.class).qualityGate(ctx, node));
        task(b, "core:assumptions", c -> (ctx, node) -> c.get(AssumptionExtractor.class).extract(ctx));
        task(b, "core:manager", c -> (ctx, node) -> c.get(ResearchManager.class).synthesize(ctx));
        task(b, "core:catalyst", c -> (ctx, node) -> c.get(CatalystHunter.class).hunt(ctx));
        task(b, "core:plan", c -> (ctx, node) -> c.get(DiagnosisGraph.class).makePlan(ctx, node));
        task(b, "core:trader", c -> (ctx, node) -> c.get(DiagnosisGraph.class).trade(ctx, node));
        task(b, "core:completeness", c -> (ctx, node) -> c.get(CompletenessGate.class).check(ctx));
        task(b, "core:pm", c -> (ctx, node) -> c.get(DiagnosisGraph.class).finalDecide(ctx, node));
        task(b, "core:neutral_debate",
            c -> (ctx, node) -> c.get(DebateNeutral.class).evaluate(ctx, PipelineContract.debateRoundsOf(ctx)));
        // Pass the ACTUAL rounds for this run: in light mode no debate has happened,
        // so the observer must not be told to review one.
        task(b, "core:observer",
            c -> (ctx, node) -> c.get(BiasHunter.class).observe(ctx,
                "light".equals(ctx.getAs(DiagnosisKeys.MODE)) ? 0 : PipelineContract.debateRoundsOf(ctx)));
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
        // LLM 凭据单一持有者（启动快照 + /api/setup/llm 热更新）
        b.bind(LlmRuntimeConfig.class).to(LlmRuntimeConfig.class);
        // LLM availability gate (runtime credentials — always bound, handlers answer 503)
        b.bind(LlmReadiness.class).to(LlmReadiness.class);
        // LLM client bindings (fast / deep / thinking)
        b.bind(LlmClient.class).id("fast").to(HttpLlmClient.FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(HttpLlmClient.DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(HttpLlmClient.ThinkingLlmClient.class);

        // ═══════════════════════════════════════════════════════
        // LLM-dependent routes
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // DAG（需要 DiagnosisGraph）
        r.add(Route.get("/api/dag", BatchDiagnosisHandlers.Dag.class));

        // LLM 就绪探针
        r.add(Route.get("/api/analysis/health", SystemHandlers.Health.class));

        // 诊断完成事件（run_diagnosis 异步完成通知；TUI 用 ?after=<seq> 拉增量）
        r.add(Route.get("/api/diagnosis/events", DiagnosisEventsHandler.class));

        // Diagnosis — CN
        r.add(Route.get("/api/analysis/{code}", DiagnosisHandlers.Diagnose.class));
        r.add(Route.get("/api/analysis/{code}/stream", DiagnosisHandlers.DiagnoseStream.class));
        r.add(Route.post("/api/analysis/{code}/cancel",
            DiagnosisHandlers.CancelDiagnosis.class));
        r.add(Route.get("/api/analysis/{code}/progress",
            DiagnosisHandlers.GetDiagnosisProgress.class));
        // 前端「诊断历史」调的就是这条（stores/diagnosis.ts）；handler 一直在，
        // 模块拆分时漏了注册 → 请求落到 SPA fallback 拿到 index.html，历史页静默空。
        r.add(Route.get("/api/analysis/{code}/history", DiagnosisHandlers.GetDiagnosisHistory.class));
        r.add(Route.get("/api/analysis/{code}/report", ReportHandlers.Report.class));

        // 研究导出（Markdown 报告下载；id 固定时间戳格式，路由层拒路径穿越）
        r.add(Route.get("/api/reports", com.jujin.harness.app.research.ReportHandlers.ListReports.class));
        r.add(Route.get("/api/reports/{name}", com.jujin.harness.app.research.ReportHandlers.GetReport.class));

        // Batch diagnosis / Compare
        r.add(Route.get("/api/analysis/batch/{market}", BatchDiagnosisHandlers.BatchDiagnose.class));
        r.add(Route.get("/api/compare", CompareHandlers.Compare.class));

        // 组合成交（需要 DiagnosisGraph 出交易计划）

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

    /** GET /api/diagnosis/events?after=<seq> — 诊断完成/失败事件增量（只读）。 */
    public static final class DiagnosisEventsHandler implements com.jujin.freeway.http.route.RouteHandler {
        private final DiagnosisEventFeed feed;
        private final com.jujin.harness.app.ops.AdminAuth admin;

        public DiagnosisEventsHandler(@com.jujin.freeway.ioc.annotation.Inject DiagnosisEventFeed feed,
                                      @com.jujin.freeway.ioc.annotation.Inject
                                      com.jujin.harness.app.ops.AdminAuth admin) {
            this.feed = feed;
            this.admin = admin;
        }

        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            long after = 0;
            try {
                String raw = com.jujin.harness.market.DataUtils.queryParam(ctx, "after");
                if (raw != null && !raw.isBlank()) after = Long.parseLong(raw.trim());
            } catch (Exception ignored) {
                // 非法游标按 0 处理（全量回放最近事件）
            }
            ctx.sendJson(200, feed.since(after));
        }
    }
}
