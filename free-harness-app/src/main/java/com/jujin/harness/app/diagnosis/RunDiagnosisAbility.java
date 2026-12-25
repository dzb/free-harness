package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.DiagnosisInFlight;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.service.StockInfoIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * 主动诊断能力 — 把「发起一次新诊断」暴露成 agent 工具 {@code run_diagnosis}。
 *
 * <p><b>为什么需要</b>：此前 agent 工具里只有 {@code get_latest_diagnosis}（读缓存）和
 * {@code ask_analyst}（诊断内部追问），**没有发起新诊断的工具**——用户在普通对话里说
 * 「诊断一下茅台」，agent 只能答"没有这个能力"。
 *
 * <p><b>执行链路与 {@code /diag} 完全同一条</b>：{@link DiagnosisRunService}
 * （指纹 → 当日缓存 → 在途守卫 → light/full/quick 分派 → 落账本），不另造管线。
 *
 * <p><b>防递归</b>：本能力只登记在 chat 的 AgentSpec 里；PM 编排诊断（pm-loop）与
 * analyst 的工具面里没有它——否则诊断会自己诊断自己。
 */
public final class RunDiagnosisAbility implements Ability {

    private static final Logger LOG = LoggerFactory.getLogger(RunDiagnosisAbility.class);

    /** 同步等待上限（waitSeconds 参数范围）。 */
    static final int MAX_WAIT_SECONDS = 60;
    /** 摘要截断（工具返回给模型的体积上限）。 */
    static final int SUMMARY_MAX = 300;

    private final DiagnosisRunService runs;
    private final StockInfoIndex index;
    private final DiagnosisEventFeed events;
    private final CompareStocksAbility compare;
    private final com.jujin.harness.market.store.AccountStore accounts;
    private final DiagnosisGraph graph;
    private final DiagnosisChatNotifier chatNotifier;
    private final java.util.concurrent.ExecutorService background;

    @Inject
    public RunDiagnosisAbility(DiagnosisRunService runs, StockInfoIndex index,
                               DiagnosisEventFeed events, CompareStocksAbility compare,
                               com.jujin.harness.market.store.AccountStore accounts,
                               DiagnosisGraph graph, DiagnosisChatNotifier chatNotifier,
                               com.jujin.harness.app.BackgroundExecutor background) {
        this.runs = runs;
        this.index = index;
        this.events = events;
        this.compare = compare;
        this.accounts = accounts;
        this.graph = graph;
        this.chatNotifier = chatNotifier;
        this.background = background;
    }

    /** Compatibility constructor for unit tests/old wiring; owns a private executor. */
    public RunDiagnosisAbility(DiagnosisRunService runs, StockInfoIndex index,
                               DiagnosisEventFeed events, CompareStocksAbility compare,
                               com.jujin.harness.market.store.AccountStore accounts,
                               DiagnosisGraph graph, DiagnosisChatNotifier chatNotifier) {
        this(runs, index, events, compare, accounts, graph, chatNotifier,
            new com.jujin.harness.app.BackgroundExecutor());
    }

    /** 兼容构造（无账户/图依赖——单测/旧装配）。 */
    public RunDiagnosisAbility(DiagnosisRunService runs, StockInfoIndex index,
                               DiagnosisEventFeed events, CompareStocksAbility compare) {
        this(runs, index, events, compare, null, null, null);
    }

    /** 兼容构造（无事件流——单测/旧装配）。 */
    public RunDiagnosisAbility(DiagnosisRunService runs, StockInfoIndex index) {
        this(runs, index, new DiagnosisEventFeed(), null);
    }

    @Override public String id() { return "diagnosis-run"; }

    @Override public String title() { return "主动诊断"; }

    @Override public String whenToUse() {
        return "用户说「诊断/分析/看看某只股票」时要发起一次**新的**诊断（不是读缓存）。"
            + "只给名称（如「茅台」）也可以，工具内部会解析代码。";
    }

    /** 诊断是重操作但由用户显式要求发起，幂等性由在途守卫保证 → 免审批。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "run_diagnosis".equals(toolName) || "cancel_diagnosis".equals(toolName)
            || "compare_diagnoses".equals(toolName);
    }

    /** 诊断是用户显式发起、可取消、有在途防重入的只读分析；HEAVY 不应再变成逐次审批。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "run_diagnosis".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        if (compare != null) out.addAll(compare.tools(run));
        out.add(ToolDef.builder("run_diagnosis").heavy()
            .description("**用户说「诊断/分析/看看某只股票」时使用**（发起新诊断，不是读缓存）。"
                + "只给名称也可以（如「茅台」会自动解析成代码）。"
                + "**发起后立即返回 running**，完成后用 get_latest_diagnosis 查结果；"
                + "进度用 get_diagnosis_progress 查（当前节点/已完成节点/耗时/预算），"
                + "需要取消用 cancel_diagnosis。"
                + "**不要重复发起**同一 (code,style,mode) 的任务——在跑时会返回「进行中」。"
                + "full 通常比 light 慢；整跑硬预算约 " + timeoutText() + "。"
                + "需要短等可传 waitSeconds（0–60，默认 0）。")
            .param("code", "string", false, "6 位股票代码（与 name 二选一）")
            .param("name", "string", false, "股票名称/简称（如 茅台、宁德时代；解析不到会列候选）")
            .param("depth", "string", false, "quick|light|full（默认 light）")
            .param("waitSeconds", "integer", false, "最多同步等待秒数（0–60，默认 0 = 立即返回 running）")
            .timeoutMs(300_000)
            .executor(args -> {
                String codeArg = args != null ? args.getString("code") : null;
                String nameArg = args != null ? args.getString("name") : null;
                String depth = args != null && args.getString("depth") != null
                    ? args.getString("depth").strip().toLowerCase() : "light";
                if (!List.of("quick", "light", "full").contains(depth)) {
                    return "depth 只能是 quick|light|full（收到: " + depth + "）";
                }
                int waitSeconds = 0;
                Integer rawWait = args != null ? args.getInt("waitSeconds") : null;
                if (rawWait != null) waitSeconds = Math.max(0, Math.min(60, rawWait));

                var resolved = resolve(codeArg, nameArg);
                if (resolved.error() != null) return resolved.error();
                String code = resolved.code();
                String name = nameOf(code);
                String account = run != null ? run.get("account", String.class) : null;
                String styleId = styleIdFor(account);
                String sessionId = run != null ? run.get("sessionId", String.class) : null;
                long startedAtMs = System.currentTimeMillis();

                // 只读预检用于快速回包；真正的单飞由 DiagnosisRunService 按完整
                // (market,code,style,mode) key 原子领取。不要在这里 begin——
                // 那会让同码不同深度被错误挡掉，并与 service 的 key 重复。
                if (sameKeyActive(code, styleId, depth)) {
                    return inFlightPayload(code, name, depth);
                }

                var future = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> runBlocking(code, depth, styleId, account), background);
                future.whenComplete((r, err) -> {
                    if (err != null) {
                        if (inFlightCause(err) != null) return; // 同 key 竞争失败：已有在跑，不发失败事件
                        events.emit(code, name, null, null, null, true,
                            rootMessage(err));
                        return;
                    }
                    var result = r != null ? r.result() : null;
                    String eventName = result != null && result.tickerName() != null
                        && !result.tickerName().isBlank() ? result.tickerName() : name;
                    events.emit(code, eventName,
                        result != null && result.decision() != null ? result.decision().name() : null,
                        result != null ? result.confidence() : null,
                        result != null ? result.ticker() + "@" + result.date() : null,
                        false, null);
                });

                if (waitSeconds > 0) {
                    try {
                        var done = future.get(waitSeconds, java.util.concurrent.TimeUnit.SECONDS);
                        return done.isCached()
                            ? formatCached(code, done.cached().get(), 0)
                            : format(code, done.result(), 0);
                    } catch (java.util.concurrent.TimeoutException e) {
                        notifyCompletionWhenDone(future, sessionId, code, name, depth, startedAtMs);
                        return runningPayload(code, name, depth,
                            "已等 " + waitSeconds + "s 仍未完成");
                    } catch (java.util.concurrent.ExecutionException e) {
                        if (inFlightCause(e) != null) return inFlightPayload(code, name, depth);
                        return "诊断启动失败：" + rootMessage(e);
                    } catch (Exception e) {
                        if (e instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                        notifyCompletionWhenDone(future, sessionId, code, name, depth, startedAtMs);
                        return runningPayload(code, name, depth, "已发起，等待中断");
                    }
                }
                notifyCompletionWhenDone(future, sessionId, code, name, depth, startedAtMs);
                return runningPayload(code, name, depth, null);
            })
            .build());
        out.add(ToolDef.builder("cancel_diagnosis")
            .description("取消正在执行的诊断任务（按代码；可选 mode）。取消是异步生效："
                + "请求删除 in-flight 后会中断执行/在节点边界停止，随后即可重新发起。"
                + "能查到进度用 get_diagnosis_progress。")
            .param("code", "6 位股票代码")
            .param("mode", "string", false, "可选 quick|light|full；缺省取消该代码全部在途诊断")
            .timeoutMs(5_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null || code.isBlank()) return "code 参数缺失";
                String norm = TickerNormalizer.normalize(code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                String mode = args.getString("mode");
                if (mode != null && !mode.isBlank()) {
                    String raw = mode.strip().toLowerCase();
                    if (!List.of("quick", "pm", "pm-loop", "light", "full").contains(raw)) {
                        return "mode 只能是 quick|light|full（收到: " + mode + "）";
                    }
                    mode = DiagnosisRunService.canonicalMode(raw);
                }
                var cancelled = com.jujin.harness.diagnosis.DiagnosisProgressRegistry
                    .cancelForCode(norm, mode);
                if (cancelled.isEmpty()) {
                    return "{\"state\":\"not_running\",\"code\":\"" + norm
                        + "\",\"hint\":\"该代码当前没有在途诊断（或已结束）\"}";
                }
                var ids = new java.util.ArrayList<String>();
                for (var r : cancelled) ids.add(r.runId());
                return "{\"code\":\"" + norm + "\",\"state\":\"cancelling\","
                    + "\"runIds\":" + com.jujin.freeway.commons.json.JsonUtils.toJson(ids) + "}";
            })
            .build());
        return List.copyOf(out);
    }

    private String timeoutText() {
        long min = timeoutMs() / 60_000L;
        return min > 0 ? min + " 分钟" : "25 分钟";
    }

    private long timeoutMs() {
        return runs != null ? runs.timeoutMs() : 25L * 60_000L;
    }

    private static DiagnosisRunService.InFlightException inFlightCause(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof DiagnosisRunService.InFlightException ie) return ie;
            cur = cur.getCause() == cur ? null : cur.getCause();
        }
        return null;
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur != null && cur.getCause() != null && cur.getCause() != cur) cur = cur.getCause();
        return cur == null || cur.getMessage() == null ? String.valueOf(t) : cur.getMessage();
    }

    /** 快速预检：只挡相同 (style,mode) key 的在途任务；不同 depth 可并行。 */
    static boolean sameKeyActive(String code, String depth) {
        return sameKeyActive(code, "momentum", depth);
    }

    static boolean sameKeyActive(String code, String styleId, String depth) {
        String mode = DiagnosisRunService.canonicalMode(depth);
        return DiagnosisInFlight.activeFor(Market.CN.name(), code).stream()
            .anyMatch(a -> styleId.equals(a.style()) && mode.equals(a.mode()));
    }

    /** 代码/名称解析结果（error 非空 = 解析失败文案）。 */
    record Resolved(String code, String error) {}

    /**
     * 解析目标股票：优先 code（规范化校验），否则用 {@link StockInfoIndex#search} 按名称解析。
     * 纯逻辑（index 可注入假实现），单测友好。
     */
    Resolved resolve(String codeArg, String nameArg) {
        return resolveWith(codeArg, nameArg, q -> index != null ? index.search(q, 5) : List.of());
    }

    /** 纯逻辑（searcher 可注入，单测友好）。 */
    static Resolved resolveWith(String codeArg, String nameArg,
                                java.util.function.Function<String, List<StockIdentity>> searcher) {
        if (codeArg != null && !codeArg.isBlank()) {
            String norm = TickerNormalizer.normalize(codeArg.strip(), Market.CN);
            if (norm.isEmpty()) return new Resolved(null, "非法股票代码: " + codeArg
                + "（需要 6 位 A 股代码，或改用 name 参数给名称）");
            return new Resolved(norm, null);
        }
        if (nameArg == null || nameArg.isBlank()) {
            return new Resolved(null, "需要 code（6 位代码）或 name（股票名称）之一");
        }
        List<StockIdentity> hits = searcher != null
            ? searcher.apply(nameArg.strip()) : List.of();
        if (hits.isEmpty()) {
            return new Resolved(null, "没有找到与「" + nameArg + "」匹配的股票 — "
                + "请提供 6 位代码，或换个更完整的名称");
        }
        var first = hits.get(0);
        if (hits.size() > 1) {
            var candidates = new ArrayList<String>();
            for (var h : hits) candidates.add(h.code() + " " + h.name());
            return new Resolved(first.code(), "「" + nameArg + "」匹配到多只股票: "
                + String.join(" / ", candidates) + " — 请用 code 参数指定其中一只");
        }
        return new Resolved(first.code(), null);
    }

    /** 同步执行一次诊断（在异步线程里跑）；异常原样抛给 whenComplete。 */
    DiagnosisRunService.Outcome runBlocking(String code, String depth) {
        return runBlocking(code, depth, "momentum", null);
    }

    /** 带账户风格与账户归属的同步执行（chat 与批量诊断同口径）。 */
    DiagnosisRunService.Outcome runBlocking(String code, String depth, String styleId, String account) {
        return runs.run(new DiagnosisRunService.Request(
            Market.CN, code, InvestStyleProfile.of(styleId), depth,
            account, null, null, true));
    }

    /** 账户 investStyle 优先；无账户/读不到时回落 DiagnosisGraph 默认（无图时保留旧 trend）。 */
    private String styleIdFor(String accountId) {
        try {
            if (accounts != null && accountId != null && !accountId.isBlank()) {
                var a = accounts.account(accountId);
                if (a != null && a.investStyle() != null && !a.investStyle().isBlank()) {
                    return InvestStyleProfile.of(a.investStyle()).id();
                }
            }
        } catch (Exception ignored) {
            // 账户不存在/读取失败 → 走图默认
        }
        return graph != null ? graph.defaultStyleId() : "momentum";
    }

    /**
     * 仅在调用方返回了 running（未同步拿到结果）时，完成后再写一条助手消息到
     * 发起会话；同步拿到结果的分支（get 成功）不挂此回调，避免同一结果出现两次。
     */
    void notifyCompletionWhenDone(
        java.util.concurrent.CompletableFuture<DiagnosisRunService.Outcome> future,
        String sessionId, String code, String name, String depth, long startedAtMs) {
        if (chatNotifier == null || sessionId == null || sessionId.isBlank()) return;
        future.whenComplete((out, err) -> {
            if (err != null && inFlightCause(err) != null) return;  // 同 key 竞争失败不发假通知
            String text = completionMessage(code, name, depth,
                Math.max(0, System.currentTimeMillis() - startedAtMs), out, err);
            if (text == null) return;
            try {
                if (!chatNotifier.append(sessionId, text)) {
                    LOG.info("后台诊断完成通知未写入会话（正忙/不存在） code={} session={}",
                        code, sessionId);
                }
            } catch (RuntimeException e) {
                LOG.warn("后台诊断完成通知写入失败（忽略） code={}: {}", code, e.getMessage());
            }
        });
    }

    /** 后台完成后的会话消息：成功给结果摘要，失败给可见的错误原因。 */
    static String completionMessage(String code, String name, String depth, long elapsedMs,
                                    DiagnosisRunService.Outcome out, Throwable err) {
        String label = code + (name != null && !name.isBlank() ? " " + name : "");
        if (err != null) {
            return "⚠️ 后台诊断失败（" + label + " · " + depth + "）：" + rootMessage(err);
        }
        if (out == null) return null;
        if (out.isCached()) {
            return "📄 后台诊断完成（" + depth + "，命中当日缓存）\n"
                + formatCached(code, out.cached().get(), elapsedMs);
        }
        return "📄 后台诊断完成（" + depth + "）\n"
            + format(code, out.result(), elapsedMs);
    }

    /** 立即返回的 running 载荷（工具返回值是给模型读的文本）。 */
    String runningPayload(String code, String name, String depth, String extra) {
        var started = DiagnosisInFlight.startedAtMs(Market.CN.name(), code);
        var m = new LinkedHashMap<String, Object>();
        m.put("state", "running");
        m.put("code", code);
        if (name != null) m.put("name", name);
        m.put("mode", depth);
        if (started.isPresent()) m.put("startedAt", started.getAsLong());
        if (extra != null) m.put("note", extra);
        m.put("timeoutMs", timeoutMs());
        m.put("hint", "用 get_diagnosis_progress 查节点进度/已完成节点/耗时；"
            + "完成后用 get_latest_diagnosis 查结果。");
        return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
    }

    /** 已在途时的返回（不重复发起）。 */
    String inFlightPayload(String code, String name, String depth) {
        var active = DiagnosisInFlight.activeFor(Market.CN.name(), code);
        long now = System.currentTimeMillis();
        long maxElapsed = 0;
        var runs = new java.util.ArrayList<Map<String, Object>>();
        for (var a : active) {
            long elapsed = a.startedAtMs() > 0 ? Math.max(0, now - a.startedAtMs()) : 0;
            maxElapsed = Math.max(maxElapsed, elapsed);
            var rm = new LinkedHashMap<String, Object>();
            rm.put("mode", a.mode());
            rm.put("style", a.style());
            rm.put("startedAt", a.startedAtMs());
            rm.put("elapsedMs", elapsed);
            rm.put("state", "running");
            runs.add(rm);
        }
        var m = new LinkedHashMap<String, Object>();
        m.put("state", "running");
        m.put("code", code);
        if (name != null) m.put("name", name);
        m.put("requestedMode", depth);
        m.put("inFlight", runs);
        m.put("elapsedMs", maxElapsed);
        m.put("timeoutMs", timeoutMs());
        m.put("hint", "该代码已有诊断在跑，不要重复发起；用 get_diagnosis_progress 查节点进度，"
            + "完成后用 get_latest_diagnosis 查询。不同 depth 可并行（见 inFlight[].mode）。");
        return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
    }

    /** 名称（用于回包；索引缺失时 null）。 */
    String nameOf(String code) {
        try {
            var id = index != null ? index.getIdentity(code) : null;
            return id != null ? id.name() : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ── 结果精简 ────────────────────────────────────────────

    static String format(String code, DiagnosisResult r, long elapsedMs) {
        var sb = new StringBuilder();
        sb.append(code);
        if (r != null && r.tickerName() != null && !r.tickerName().isBlank()) {
            sb.append(" ").append(r.tickerName());
        }
        sb.append(" 诊断完成（").append(elapsedMs / 1000.0).append("s）\n");
        if (r == null) {
            sb.append("（无结果对象 — 请用 report_url 查看）\n");
            return sb.append(reportUrl(code)).toString();
        }
        sb.append("- 决策: ").append(r.decision() != null ? r.decision() : "—")
          .append(" · 置信度: ").append(r.confidence() != null ? r.confidence() : "—").append('\n');
        if (r.position() != null) sb.append("- 建议仓位: ").append(r.position()).append("%\n");
        String summary = firstNonBlank(r.reasoning(), r.debateSummary());
        if (summary != null) sb.append("- 摘要: ").append(clip(summary, SUMMARY_MAX)).append('\n');
        if (r.keyFactor() != null) sb.append("- 关键因素: ").append(clip(r.keyFactor(), 200)).append('\n');
        if (r.invalidation() != null) {
            sb.append("- 失效条件: ").append(clip(r.invalidation(), 200)).append('\n');
        }
        sb.append("- 完整报告: ").append(reportUrl(code));
        return sb.toString();
    }

    static String formatCached(String code, Map<String, Object> cached, long elapsedMs) {
        var sb = new StringBuilder(code).append(" 诊断完成（命中当日缓存，")
            .append(elapsedMs).append("ms）\n");
        sb.append("- 决策: ").append(string(cached.get("decision")))
          .append(" · 置信度: ").append(string(cached.get("confidence"))).append('\n');
        if (cached.get("position") != null) {
            sb.append("- 建议仓位: ").append(cached.get("position")).append("%\n");
        }
        String summary = string(cached.get("summary"));
        if (summary == null) summary = string(cached.get("reasoning"));
        if (summary != null) sb.append("- 摘要: ").append(clip(summary, SUMMARY_MAX)).append('\n');
        sb.append("- 完整报告: ").append(reportUrl(code));
        return sb.toString();
    }

    static String reportUrl(String code) {
        // The registered analysis route also serves cached/recent diagnosis detail.
        return "/api/analysis/" + code;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b != null && !b.isBlank() ? b : null);
    }

    private static String string(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    static String clip(String s, int max) {
        if (s == null) return null;
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() > max ? one.substring(0, max) + "…" : one;
    }

    /** 结果精简字段（供单测断言形状）。 */
    static Map<String, Object> compact(String code, DiagnosisResult r, long elapsedMs) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("name", r != null ? r.tickerName() : null);
        m.put("decision", r != null && r.decision() != null ? r.decision().name() : null);
        m.put("confidence", r != null ? r.confidence() : null);
        m.put("position", r != null ? r.position() : null);
        m.put("summary", r != null ? clip(firstNonBlank(r.reasoning(), r.debateSummary()), SUMMARY_MAX) : null);
        m.put("report_url", reportUrl(code));
        m.put("elapsedMs", elapsedMs);
        return m;
    }
}
