package com.jujin.harness.diagnosis.ability;
import com.jujin.harness.diagnosis.DiagnosisInFlight;
import com.jujin.harness.diagnosis.DiagnosisProgressRegistry;
import com.jujin.harness.diagnosis.store.DiagnosisSummaryFormatter;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;

import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 诊断历史能力 — 把当日已缓存的诊断结果作为工具暴露。
 *
 * <p>chat 里"600519 之前诊过吗/诊断结果是什么"直接读缓存返回，不触发重跑；
 * 缓存没有时工具明说"未诊断过"，由 LLM 引导用户发起诊断。
 *
 * <p>驻 analyst 模块：依赖 {@link JsonlDiagnosisStore}（data 不依赖 analyst）。
 * 查询只读；reflect_diagnosis 为写副作用（复盘写入）。
 */
public final class DiagnosisHistoryAbility implements Ability {

    private final JsonlDiagnosisStore store;

    private final com.jujin.harness.diagnosis.experience.ExperienceLoop experience;
    private final PulseAbility pulse;
    private final PortfolioSentimentAbility sentiment;

    @com.jujin.freeway.ioc.annotation.Inject
    public DiagnosisHistoryAbility(JsonlDiagnosisStore store,
                                   com.jujin.harness.diagnosis.experience.ExperienceLoop experience,
                                   PulseAbility pulse,
                                   PortfolioSentimentAbility sentiment) {
        this.experience = experience;
        this.store = store;
        this.pulse = pulse;
        this.sentiment = sentiment;
    }

    /** 兼容构造（单测/旧装配）：不加组合工具。 */
    public DiagnosisHistoryAbility(JsonlDiagnosisStore store,
                                   com.jujin.harness.diagnosis.experience.ExperienceLoop experience) {
        this(store, experience, null, null);
    }

    @Override public String id() { return "diagnosis-history"; }

    /** 复盘反思是低风险的本地经验账本写入；只读诊断查询不变。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "reflect_diagnosis".equals(toolName);
    }

    @Override public String title() { return "诊断历史"; }

    @Override public String whenToUse() {
        return "查询某股票当日已缓存的诊断结果（决策/置信度/仓位/摘要），不重新诊断。"
            + "缓存没有时如实回答未诊断过，并引导用户输入股票代码发起诊断。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        if (pulse != null) out.addAll(pulse.tools(run));
        if (sentiment != null) out.addAll(sentiment.tools(run));
        out.addAll(List.of(ToolDef.builder("get_latest_diagnosis")
            .description("查询最近一次已缓存的诊断结果（可能非当日，须向用户标注日期）。不会发起新诊断；要当日结论请重新诊断。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 参数缺失";
                String norm = com.jujin.harness.market.TickerNormalizer.normalize(
                    code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                // 在途优先：正在跑的诊断还没落账本，返回进度 + 上一次可用结论，而不是只说“在跑”。
                var progressRuns = DiagnosisProgressRegistry.runsForCode(norm);
                var activeRuns = new ArrayList<DiagnosisProgressRegistry.Run>();
                for (var r : progressRuns) if (r.active()) activeRuns.add(r);
                var diag = store.loadLatest(norm, Market.CN, null);
                if (!activeRuns.isEmpty()) return runningView(norm, activeRuns, diag);
                if (DiagnosisInFlight.inFlightFor(Market.CN.name(), norm)) {
                    // 兼容不含进度台账的旧在途任务
                    var m = new LinkedHashMap<String, Object>();
                    m.put("state", "running");
                    m.put("code", norm);
                    var active = new ArrayList<Map<String, Object>>();
                    for (var a : DiagnosisInFlight.activeFor(Market.CN.name(), norm)) {
                        var am = new LinkedHashMap<String, Object>();
                        am.put("mode", a.mode());
                        am.put("style", a.style());
                        am.put("startedAt", a.startedAtMs());
                        active.add(am);
                    }
                    m.put("inFlight", active);
                    m.put("hint", "诊断仍在进行中；进度用 get_diagnosis_progress 查，稍后再用 get_latest_diagnosis 查结果");
                    return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
                }
                var latestAttempt = progressRuns.isEmpty() ? null : progressRuns.get(0);
                if (latestAttempt != null && !latestAttempt.active()
                        && latestAttempt.finishedAtMs() > 0
                        && System.currentTimeMillis() - latestAttempt.finishedAtMs() <= 60 * 60_000L
                        && !"succeeded".equals(latestAttempt.state())) {
                    return failedAttemptView(norm, latestAttempt, diag);
                }
                if (diag.isEmpty()) return norm + " 近期未诊断过 — 请用户直接输入股票代码发起诊断";
                return format(diag.get());
            })
            .build(),
        ToolDef.builder("get_diagnosis_progress")
            .description("查询诊断任务的执行进度（只读）：当前节点、已完成/各节点状态与耗时、"
                + "总耗时、剩余预算、是否正在取消。诊断已经在跑时用它判断是否在推进，"
                + "不要因为耗时长就断言卡死。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000).maxOutputChars(20_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 参数缺失";
                String norm = com.jujin.harness.market.TickerNormalizer.normalize(
                    code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                var runs = DiagnosisProgressRegistry.runsForCode(norm);
                return progressJson(norm, runs);
            })
            .build(),
        ToolDef.builder("get_diagnosis_trend")
            .description("查看一只股票的历史诊断走势（**只读历史，不触发新诊断**）："
                + "按时间列出决策/置信度，给出趋势（首次/维持/转向）、真正发生变化的点与置信度变化。"
                + "用户问「之前诊断怎么变的 / 一直是什么看法」时用；要最新结论用 get_latest_diagnosis 或 run_diagnosis。")
            .param("code", "6 位股票代码")
            .param("limit", "integer", false, "回看条数（默认 10，上限 50）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 参数缺失";
                String norm = com.jujin.harness.market.TickerNormalizer.normalize(
                    code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                int limit = 10;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(50, raw));
                return trend(norm, limit);
            })
            .build(),
        ToolDef.builder("reflect_diagnosis")
            .description("对一只股票的既往诊断做复盘：决策 vs 后续行情对照，生成反思与经验沉淀。"
                + "仅当该股有诊断记忆时有效；没有则提示先诊断。")
            .param("code", "6 位股票代码")
            .timeoutMs(30_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 参数缺失";
                String norm = com.jujin.harness.market.TickerNormalizer.normalize(
                    code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                return experience.reflectNow(norm);
            })
            .build()));
        return List.copyOf(out);
    }

    /** 在途时的合并视图：进度 runs + 上一次可用诊断，两者都给。 */
    private static String runningView(String norm, List<DiagnosisProgressRegistry.Run> activeRuns,
                                      Optional<Map<String, Object>> previous) {
        var m = new LinkedHashMap<String, Object>();
        m.put("state", "running");
        m.put("code", norm);
        var runs = new ArrayList<Map<String, Object>>();
        for (var r : activeRuns) runs.add(r.snapshot());
        m.put("progress", runs);
        if (previous.isPresent()) m.put("previous", previousView(previous.get()));
        m.put("hint", "任务仍在执行（不等于卡死）。看 progress[].currentNode/nodes/remainingMs；"
            + "要取消可调用 cancel_diagnosis；完成后用 get_latest_diagnosis 取新结果。");
        return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
    }

    private static String failedAttemptView(String norm, DiagnosisProgressRegistry.Run last,
                                            Optional<Map<String, Object>> previous) {
        var m = new LinkedHashMap<String, Object>();
        m.put("state", last.state());
        m.put("code", norm);
        m.put("lastAttempt", last.snapshot());
        if (previous.isPresent()) m.put("previous", previousView(previous.get()));
        m.put("hint", "最近一次诊断尝试未成功（见 lastAttempt.error）。previous 是更早的可用结论，"
            + "不要把它当作这次的新结果。");
        return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
    }

    /** 诊断结果的精简外露（给 running/failed 视图附带上一次可用结论）。 */
    private static Map<String, Object> previousView(Map<String, Object> diag) {
        var m = new LinkedHashMap<String, Object>();
        m.put("date", diag.get("date"));
        m.put("decision", diag.get("decision"));
        m.put("confidence", diag.get("confidence"));
        if (diag.get("position") != null) m.put("position", diag.get("position"));
        m.put("text", DiagnosisSummaryFormatter.format(diag, 400));
        return m;
    }

    /* 可见测试：把进度 JSON 生成拆成静态纯函数。 */
    static String progressJson(String norm, List<DiagnosisProgressRegistry.Run> runs) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", norm);
        var list = new ArrayList<Map<String, Object>>();
        boolean anyActive = false;
        for (int i = 0; i < runs.size() && i < 3; i++) {
            var r = runs.get(i);
            if (r.active()) anyActive = true;
            list.add(r.snapshot());
        }
        m.put("active", anyActive);
        m.put("runs", list);
        m.put("note", "进度为进程内实时快照；无 run 表示当前进程没有该股诊断记录"
            + "（完成/失败/取消历史保留到内存裁剪）。");
        return com.jujin.freeway.commons.json.JsonUtils.toJson(m);
    }

    /** 历史诊断走势（文本 JSON）。 */
    String trend(String code, int limit) {
        var rows = store != null ? store.query(code, limit) : List.<Map<String, Object>>of();
        return com.jujin.freeway.commons.json.JsonUtils.toJson(summarize(code, rows));
    }

    /**
     * 走势汇总（纯逻辑，单测友好）。{@code rows} 为 store.query 口径：**最新在前**。
     *
     * <ul>
     *   <li>{@code trend}：首次（只有一条）/ 维持（最近一次与上一条同向）/ 转向（最近一次换向）；</li>
     *   <li>{@code changes}：真正发生变化的点（相邻两次 stance 不同）；</li>
     *   <li>{@code confidenceDelta}：最新 - 最早（任一端缺失为 null）。</li>
     * </ul>
     * 口径与自选情绪一致：BUY/OVERWEIGHT=偏多，SELL/UNDERWEIGHT=偏空，其余中性。
     */
    static java.util.Map<String, Object> summarize(String code, List<Map<String, Object>> rows) {
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("code", code);
        out.put("note", "基于历史诊断，不触发新诊断");
        if (rows == null || rows.isEmpty()) {
            out.put("state", "none");
            out.put("hint", "未诊断过；可 run_diagnosis 发起");
            return out;
        }
        var chrono = new java.util.ArrayList<Map<String, Object>>(rows);
        java.util.Collections.reverse(chrono);   // 转成时间正序（旧 → 新）

        var points = new java.util.ArrayList<Map<String, Object>>();
        var stances = new java.util.ArrayList<String>();
        for (var r : chrono) {
            String at = r.get("timestamp") != null ? String.valueOf(r.get("timestamp"))
                : r.get("date") != null ? String.valueOf(r.get("date")) : null;
            var p = new java.util.LinkedHashMap<String, Object>();
            p.put("at", at);
            p.put("decision", r.get("decision"));
            p.put("confidence", r.get("confidence"));
            p.put("position", r.get("position"));
            points.add(p);
            stances.add(stanceOf(r.get("decision")));
        }

        var changes = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 1; i < stances.size(); i++) {
            if (!stances.get(i).equals(stances.get(i - 1))) {
                var ch = new java.util.LinkedHashMap<String, Object>();
                ch.put("at", points.get(i).get("at"));
                ch.put("from", stances.get(i - 1));
                ch.put("to", stances.get(i));
                changes.add(ch);
            }
        }

        String trend;
        if (stances.size() == 1) trend = "首次";
        else if (!stances.get(stances.size() - 1).equals(stances.get(stances.size() - 2))) trend = "转向";
        else trend = "维持";

        Integer firstConf = asInt(chrono.get(0).get("confidence"));
        Integer lastConf = asInt(chrono.get(chrono.size() - 1).get("confidence"));

        out.put("state", "ok");
        out.put("count", points.size());
        out.put("trend", trend);
        out.put("stance", stances.get(stances.size() - 1));
        out.put("changes", changes);
        out.put("confidenceDelta", firstConf != null && lastConf != null
            ? lastConf - firstConf : null);
        out.put("points", points);
        return out;
    }

    /** 决策 → 多空口径（与 get_sentiment/自选情绪同一映射）。 */
    static String stanceOf(Object decision) {
        String d = decision != null ? String.valueOf(decision) : "";
        if ("BUY".equals(d) || "OVERWEIGHT".equals(d)) return "bullish";
        if ("SELL".equals(d) || "UNDERWEIGHT".equals(d)) return "bearish";
        return "neutral";
    }

    private static Integer asInt(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    /** 诊断记录 → 可读摘要（单一口径 = DiagnosisSummaryFormatter）。 */
    private static String format(Map<String, Object> diag) {
        return DiagnosisSummaryFormatter.format(diag, 400);
    }
}
