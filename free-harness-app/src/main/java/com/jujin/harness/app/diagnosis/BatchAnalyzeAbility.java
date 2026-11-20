package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * 批量分析自选（{@code batch_analyze} + {@code get_batch_status}）。
 *
 * <p><b>为什么异步</b>：自选 10–50 只，逐只诊断 2–5 分钟一只——同步等必然超时。
 * 发起后立即返回 {@code running}，进度用 {@code get_batch_status} 查。
 *
 * <p><b>默认跳过今日已有结果</b>（与 {@code /api/analysis/batch/{market}} 一致）：
 * {@code force=false} 时只补齐今天还没诊断过的，{@code force=true} 才全量重跑。
 *
 * <p><b>防重入</b>：同一市场同时只允许一个批次（{@link BatchAnalyzeTracker#start} 原子领取）。
 * 单只票的在途冲突（{@code DiagnosisInFlight}）计为 skippedInFlight，不算失败。
 */
public final class BatchAnalyzeAbility implements Ability {

    /** 单只诊断的执行口（{@link DiagnosisRunService} 是 final，抽接口便于单测）。 */
    interface Runner {
        Result run(String code, String mode) throws Exception;
    }

    /** 单只结果（工具只需要决策与置信度；置信度可能是 BigDecimal 或 Integer，原样透传）。 */
    record Result(String decision, Object confidence) {}

    private final Function<String, List<String>> watchlistOf;
    private final BiPredicate<String, String> existsToday;   // (code, style) → 今日已有结果
    private final Runner runner;
    private final java.util.function.BooleanSupplier llmReady;
    private final String style;
    private final String account;
    private final BatchAnalyzeTracker tracker;

    @Inject
    public BatchAnalyzeAbility(AccountStore accounts, JsonlDiagnosisStore store,
                               DiagnosisRunService runs, LlmReadiness llm,
                               DiagnosisGraph graph, BatchAnalyzeTracker tracker) {
        this(accounts != null
                ? id -> new ArrayList<>(accounts.watchlist(id))
                : id -> List.<String>of(),
            (code, styleId) -> store != null && store.existsToday(code, Market.CN, styleId),
            (code, mode) -> {
                if (runs == null) return new Result(null, null);
                String styleId = graph != null ? graph.defaultStyleId() : "trend";
                var outcome = runs.run(new DiagnosisRunService.Request(
                    Market.CN, code, InvestStyleProfile.of(styleId), mode,
                    AccountStore.DEFAULT_ID, null, null, false));
                if (outcome.isCached()) {
                    var c = outcome.cached().get();
                    return new Result(str(c.get("decision")), c.get("confidence"));
                }
                DiagnosisResult r = outcome.result();
                return new Result(r != null && r.decision() != null ? r.decision().name() : null,
                    r != null ? r.confidence() : null);
            },
            llm != null ? llm::ready : () -> true,
            graph != null ? graph.defaultStyleId() : "trend",
            AccountStore.DEFAULT_ID,
            tracker != null ? tracker : new BatchAnalyzeTracker());
    }

    /** 单测用：注入假依赖（store/run service 均为 final）。 */
    static BatchAnalyzeAbility withDeps(Function<String, List<String>> watchlistOf,
                                        BiPredicate<String, String> existsToday, Runner runner,
                                        java.util.function.BooleanSupplier llmReady,
                                        BatchAnalyzeTracker tracker) {
        return new BatchAnalyzeAbility(watchlistOf, existsToday, runner, llmReady,
            "trend", AccountStore.DEFAULT_ID, tracker);
    }

    private BatchAnalyzeAbility(Function<String, List<String>> watchlistOf,
                                BiPredicate<String, String> existsToday, Runner runner,
                                java.util.function.BooleanSupplier llmReady,
                                String style, String account, BatchAnalyzeTracker tracker) {
        this.watchlistOf = watchlistOf;
        this.existsToday = existsToday;
        this.runner = runner;
        this.llmReady = llmReady;
        this.style = style;
        this.account = account;
        this.tracker = tracker;
    }

    @Override public String id() { return "batch-analyze"; }

    @Override public String title() { return "自选批量分析"; }

    @Override public String whenToUse() {
        return "用户说「把自选都分析一遍 / 批量诊断 / 今天自选怎么样」时发起整批诊断（异步）；"
            + "进度用 get_batch_status 查。单只诊断仍用 run_diagnosis。";
    }

    /**
     * 批量分析会跑诊断（写副作用），但与 {@code run_diagnosis} 同策略免审批：
     * ① 目标固定为**用户自己的自选**，参数里没有任意代码/金额；
     * ② 默认跳过今日已有结果、同市场防重入——重复点击不会重复计费；
     * ③ 单只诊断本就免审批，整批只是同一动作的循环，逐批弹审批只增加摩擦。
     */
    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "batch_analyze".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(
        ToolDef.builder("batch_analyze")
            .description("**用户说「把自选都分析一遍/批量诊断」时用这个**（**异步**，立即返回 running）。"
                + "默认跳过今天已诊断过的自选（force=false）；force=true 才全量重跑。"
                + "同一市场已有批次在跑时直接返回进行中，不要重复发起。"
                + "进度与最近结果用 get_batch_status 查；单只诊断用 run_diagnosis。")
            .param("market", "string", false, "市场（默认 CN）")
            .param("mode", "string", false, "light|full（默认 light）")
            .param("force", "boolean", false, "true=今日已有结果也重跑（默认 false）")
            .timeoutMs(30_000)
            .executor(args -> {
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                // 缺省 light：normalizeMode(null) 会归到 full，工具面默认必须是 light
                String rawMode = args != null ? args.getString("mode") : null;
                String mode = PipelineContract.normalizeMode(
                    rawMode != null && !rawMode.isBlank() ? rawMode : PipelineContract.MODE_LIGHT);
                boolean force = args != null && Boolean.TRUE.equals(args.getBoolean("force"));
                return start(market, mode, force);
            })
            .build(),
        ToolDef.builder("get_batch_status")
            .description("批量分析（batch_analyze）的进度：running/已完成数/总数/失败数，"
                + "以及最近 10 条结果（代码、决策、置信度）。只读。")
            .param("market", "string", false, "市场（默认 CN）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                return JsonUtils.toJson(tracker.snapshot(market));
            })
            .build());
    }

    /** 发起批次：先同步算出要跑/要跳过的名单（skippedToday 立即准确），再异步跑。 */
    String start(String market, String mode, boolean force) {
        if (!llmReady.getAsBoolean()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("state", "blocked");
            m.put("market", market);
            m.put("reason", "批量诊断需要 LLM：请先在 /setup 配置 API Key");
            return JsonUtils.toJson(m);
        }
        if (tracker.running(market)) {
            var snap = tracker.snapshot(market);
            var m = new LinkedHashMap<String, Object>(snap);
            m.put("state", "running");
            m.put("hint", "该市场已有批量分析在跑；用 get_batch_status 查进度，不要重复发起");
            return JsonUtils.toJson(m);
        }

        List<String> stocks = watchlistOf.apply(account);
        var toRun = new ArrayList<String>();
        int skippedToday = 0;
        for (String code : stocks) {
            if (!force && existsToday.test(code, style)) {
                skippedToday++;
            } else {
                toRun.add(code);
            }
        }

        var batch = tracker.start(market, mode, force, toRun.size(), skippedToday);
        if (batch == null) {   // 与上面的 running 检查竞争失败（极小窗口）
            return JsonUtils.toJson(tracker.snapshot(market));
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("state", toRun.isEmpty() ? "done" : "running");
        out.put("market", market);
        out.put("mode", mode);
        out.put("force", force);
        out.put("total", toRun.size());
        out.put("skippedToday", skippedToday);
        out.put("startedAt", System.currentTimeMillis());
        if (toRun.isEmpty()) {
            tracker.finish(batch);
            out.put("hint", "自选今日都已诊断过（可 force=true 重跑）");
            return JsonUtils.toJson(out);
        }
        out.put("hint", "已发起，用 get_batch_status 查进度（每只约 2–5 分钟）");

        String marketFinal = market;
        Thread.ofVirtual().name("batch-analyze-" + marketFinal).start(() -> {
            try {
                for (String code : toRun) {
                    try {
                        Result r = runner.run(code, mode);
                        tracker.record(batch, code,
                            r != null ? r.decision() : null, r != null ? r.confidence() : null);
                    } catch (DiagnosisRunService.InFlightException e) {
                        tracker.recordInFlight(batch, code);
                    } catch (Exception e) {
                        tracker.recordError(batch, code,
                            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                    }
                }
            } finally {
                tracker.finish(batch);
            }
        });
        return JsonUtils.toJson(out);
    }

    private static String str(Object v) { return v != null ? String.valueOf(v) : null; }
}
