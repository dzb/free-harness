package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 批量分析自选（{@code batch_analyze} + {@code get_batch_status}）。
 *
 * <p><b>为什么异步</b>：自选 10–50 只，逐只诊断通常数分钟（full 更久）——同步等必然超时。
 * 发起后立即返回 {@code running}，进度用 {@code get_batch_status} 查。
 *
 * <p><b>默认跳过今日已有结果</b>（与 {@code /api/analysis/batch/{market}} 一致）：
 * {@code force=false} 时只补齐今天还没诊断过的，{@code force=true} 才全量重跑。
 *
 * <p><b>防重入</b>：同一市场同时只允许一个批次（{@link BatchAnalyzeTracker#start} 原子领取）。
 * 单只票的在途冲突（{@code DiagnosisInFlight}）计为 skippedInFlight，不算失败。
 */
public final class BatchAnalyzeAbility implements Ability {

    /**
     * 只统计不发起（运维/验收开关）：{@code -Ddiagnosis.batch.dryRun=true}。
     *
     * <p>用于核对"今日已诊几只、还会跑几只"而不触发任何真实诊断——批量诊断一旦跑起来
     * 就是逐只 LLM 计费，验收/排障时不能靠"真的跑一批"来验证跳过口径。
     */
    static final String DRY_RUN_PROP = "diagnosis.batch.dryRun";

    /** wouldRun 列表最多列多少只（超出只截断列表，计数仍完整）。 */
    static final int MAX_WOULD_RUN = 20;

    /**
     * 批量允许的模式——**不走** {@code PipelineContract.normalizeMode}：
     * 那个函数只认 light，其余一律归 full，传 quick 会静默变成最贵的 DAG 路径。
     * 这里的 quick 原样透传给 {@link DiagnosisRunService}（它在 DAG 分派前路由到 PM loop）。
     */
    static final java.util.List<String> MODES = java.util.List.of("quick", "light", "full");
    static final String DEFAULT_MODE = "light";

    /** 单只诊断的执行口（{@link DiagnosisRunService} 是 final，抽接口便于单测）。 */
    interface Runner {
        Result run(String code, String style, String mode) throws Exception;
    }

    /** 单只结果（工具只需要决策与置信度；置信度可能是 BigDecimal 或 Integer，原样透传）。 */
    record Result(String decision, Object confidence) {}

    private final Function<String, List<String>> watchlistOf;
    /** (code, mode) → 今日是否已有同口径诊断（formal 看正式诊断，quick 看 pm-loop）——见 {@link #todayDoneOf}。 */
    private final java.util.function.BiPredicate<String, String> todayDone;
    private final Runner runner;
    private final java.util.function.BooleanSupplier llmReady;
    /** 账户风格（与 /api/analysis/batch 一致：账户优先，缺省图默认）。 */
    private final Function<String, String> styleOf;
    private final String account;
    private final BatchAnalyzeTracker tracker;

    @Inject
    public BatchAnalyzeAbility(AccountStore accounts, JsonlDiagnosisStore store,
                               DiagnosisRunService runs, LlmReadiness llm,
                               DiagnosisGraph graph, BatchAnalyzeTracker tracker) {
        this(accounts != null
                ? id -> new ArrayList<>(accounts.watchlist(id))
                : id -> List.<String>of(),
            todayDoneOf(store),
            (code, styleId, mode) -> {
                if (runs == null) return new Result(null, null);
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
            acctId -> accountStyleOf(accounts, graph, acctId),
            AccountStore.DEFAULT_ID,
            tracker != null ? tracker : new BatchAnalyzeTracker());
    }

    /** 单测用：注入假依赖（store/run service 均为 final）。 */
    static BatchAnalyzeAbility withDeps(Function<String, List<String>> watchlistOf,
                                        java.util.function.BiPredicate<String, String> todayDone,
                                        Runner runner,
                                        java.util.function.BooleanSupplier llmReady,
                                        Function<String, String> styleOf,
                                        BatchAnalyzeTracker tracker) {
        return new BatchAnalyzeAbility(watchlistOf, todayDone, runner, llmReady,
            styleOf, AccountStore.DEFAULT_ID, tracker);
    }

    private BatchAnalyzeAbility(Function<String, List<String>> watchlistOf,
                                java.util.function.BiPredicate<String, String> todayDone, Runner runner,
                                java.util.function.BooleanSupplier llmReady,
                                Function<String, String> styleOf,
                                String account, BatchAnalyzeTracker tracker) {
        this.watchlistOf = watchlistOf;
        this.todayDone = todayDone;
        this.runner = runner;
        this.llmReady = llmReady;
        this.styleOf = styleOf;
        this.account = account;
        this.tracker = tracker;
    }

    /**
     * 「今日已诊」判定：**任意风格**的正式诊断都算。
     *
     * <p>为什么不用 {@code store.existsToday(code, market, style)}：它是**风格严格匹配**的
     *（只认 investStyle 相同或别名等价的条目）。实测 600519 今日的正式诊断落的是
     * momentum 风格，而账户风格是 value —— 风格作用域下判为"今天没诊过"，整批重跑 =
     * 白花钱。批量分析的目的是"补齐今天没诊的"，与风格无关，故按任意风格判。
     * pm-loop 条目仍排除（{@code loadRecent} 默认 FORMAL），quick 不冒充正式诊断。
     */
    static java.util.function.BiPredicate<String, String> todayDoneOf(JsonlDiagnosisStore store) {
        return (code, mode) -> {
            if (store == null) return false;
            try {
                boolean quick = "quick".equals(mode);
                String today = com.jujin.harness.market.TimeUtils.nowCn().toString();
                // quick 批次只认 pm-loop 条目（quick 结果落账带 orchestration=pm-loop）；
                // light/full 只认正式 DAG（FORMAL 已排除 pm-loop）——两套口径不能混。
                var scope = quick ? JsonlDiagnosisStore.DiagnosisScope.ALL
                    : JsonlDiagnosisStore.DiagnosisScope.FORMAL;
                for (var row : store.loadRecent(code, Market.CN, null, 10, scope)) {
                    if (!today.equals(String.valueOf(row.get("date")))) continue;
                    if (quick && !"pm-loop".equals(row.get("orchestration"))) continue;
                    // 整跑失败仍留在账本供审计，但不能算“今日已完成”。
                    if (isFailed(row)) continue;
                    return true;
                }
            } catch (Exception ignored) {
                // 判定失败按"没诊过"——宁可多跑一只，也不吞用户的数据
            }
            return false;
        };
    }

    /** 账本条目是否整跑失败（status 或旧 failedNodes 标记）。 */
    private static boolean isFailed(java.util.Map<String, Object> row) {
        if ("failed".equals(String.valueOf(row.get("status")))) return true;
        Object failed = row.get("failedNodes");
        return failed != null && String.valueOf(failed).contains("pm_loop:failed");
    }

    /** 跳过口径（返回里如实标注）：quick 批次看 pm-loop 条目，其余看正式诊断。 */
    static String skipScopeOf(String mode) {
        return "quick".equals(mode) ? "quick" : "formal";
    }

    /** 账户风格（与 /api/analysis/batch/{market} 同口径：账户优先，缺省图默认）。 */
    static String accountStyleOf(AccountStore accounts, DiagnosisGraph graph, String acctId) {
        try {
            var a = accounts != null ? accounts.account(acctId) : null;
            if (a != null && a.investStyle() != null && !a.investStyle().isBlank()) {
                return a.investStyle();
            }
        } catch (Exception ignored) {
            // 账户读不到 → 回落图默认
        }
        return graph != null ? graph.defaultStyleId() : "value";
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
        ToolDef.builder("batch_analyze").heavy()
            .description("**用户说「把自选都分析一遍/批量诊断」时用这个**（**异步**，立即返回 running）。"
                + "模式：`quick`（PM loop，约 light 的 1/5 token）| `light`（默认）| `full`（正式 DAG，最贵）——"
                + "批量默认 light；只有用户明确要「快速过一遍」才用 quick、要正式完整结论才用 full。"
                + "跳过口径：light/full 跳过今日已有**正式**诊断；quick 跳过今日已有 **quick/pm-loop** 结果"
                + "（返回里的 skipScope 会写明口径）。force=true 不跳过。"
                + "同一市场已有批次在跑时直接返回进行中，不要重复发起。"
                + "进度与最近结果用 get_batch_status 查；单只诊断用 run_diagnosis。")
            .param("market", "string", false, "市场（默认 CN）")
            .param("mode", "string", false, "quick|light|full（默认 light；quick≈1/5 token，light 轻量 DAG，full 完整 DAG）")
            .param("force", "boolean", false, "true=今日已有结果也重跑（默认 false）")
            .timeoutMs(30_000)
            .executor(args -> {
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                String rawMode = args != null ? args.getString("mode") : null;
                String mode = rawMode == null || rawMode.isBlank()
                    ? DEFAULT_MODE : rawMode.strip().toLowerCase();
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
        if (!MODES.contains(mode)) {
            // 不静默归一：非法模式明确报错，避免 quick 被吃掉后悄悄跑最贵的 full
            var err = new LinkedHashMap<String, Object>();
            err.put("state", "error");
            err.put("market", market);
            err.put("reason", "mode 只能是 " + String.join("|", MODES) + "（收到: " + mode + "）");
            return JsonUtils.toJson(err);
        }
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
            // 与首次发起的响应同口径：total = 自选总数 = 跳过 + 待跑
            int wouldRun = snap.get("total") instanceof Number n ? n.intValue() : 0;
            int skipped = snap.get("skippedToday") instanceof Number s2 ? s2.intValue() : 0;
            m.put("wouldRunCount", wouldRun);
            m.put("total", skipped + wouldRun);
            m.put("skipScope", skipScopeOf(String.valueOf(snap.get("mode"))));
            m.put("hint", "该市场已有批量分析在跑；用 get_batch_status 查进度，不要重复发起");
            return JsonUtils.toJson(m);
        }

        List<String> stocks = watchlistOf.apply(account);
        String style = styleOf != null ? styleOf.apply(account) : "value";
        var toRun = new ArrayList<String>();
        int skippedToday = 0;
        for (String code : stocks) {
            if (!force && todayDone.test(code, mode)) {
                skippedToday++;
            } else {
                toRun.add(code);
            }
        }

        if (Boolean.getBoolean(DRY_RUN_PROP)) {
            var dry = new LinkedHashMap<String, Object>();
            dry.put("state", "dryRun");
            dry.put("market", market);
            dry.put("mode", mode);
            dry.put("force", force);
            // total = 自选总数 = 跳过 + 待跑（对不上就是 bug）
            dry.put("total", skippedToday + toRun.size());
            dry.put("skippedToday", skippedToday);
            dry.put("wouldRunCount", toRun.size());
            dry.put("skipScope", skipScopeOf(mode));
            dry.put("accountStyle", style);
            dry.put("wouldRun", new ArrayList<>(
                toRun.subList(0, Math.min(MAX_WOULD_RUN, toRun.size()))));
            dry.put("truncated", toRun.size() > MAX_WOULD_RUN);
            dry.put("hint", "dryRun（-D" + DRY_RUN_PROP + "）：只统计不发起；去掉该参数即为真实批次");
            return JsonUtils.toJson(dry);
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
        out.put("total", skippedToday + toRun.size());   // = skippedToday + wouldRunCount
        out.put("wouldRunCount", toRun.size());
        out.put("skippedToday", skippedToday);
        out.put("skipScope", skipScopeOf(mode));
        out.put("startedAt", System.currentTimeMillis());
        if (toRun.isEmpty()) {
            tracker.finish(batch);
            out.put("hint", "自选今日都已诊断过（可 force=true 重跑）");
            return JsonUtils.toJson(out);
        }
        out.put("hint", "已发起，用 get_batch_status 查进度（每只通常数分钟，full 可能更久；"
            + "单只用 get_diagnosis_progress 看节点进度/预算）");

        String marketFinal = market;
        Thread.ofVirtual().name("batch-analyze-" + marketFinal).start(() -> {
            try {
                for (String code : toRun) {
                    try {
                        Result r = runner.run(code, style, mode);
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
