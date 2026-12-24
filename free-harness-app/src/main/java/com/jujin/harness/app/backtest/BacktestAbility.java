package com.jujin.harness.app.backtest;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.store.CalibrationProposalStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测能力 — Harness"实验执行器"的 agent 工具面（Job 模式：提交→轮询→读结果）。
 *
 * <p>审批：提交/查询计算 job 无持仓副作用 → autoAllow 放行；
 * {@link BacktestGuard} single-flight 串行化兜底（资源竞争由守卫管，不由审批管）。
 *
 * <p>驻 app 模块：依赖 {@link BacktestRunService}（引擎编排只在 app 可见）。
 */
public final class BacktestAbility implements Ability {

    private final BacktestRunService jobs;
    private final ParameterCalibrationService calibration;
    private final CalibrationProposalStore proposals;
    private final Path dataRoot;

    /** agent 可动的标定旋钮白名单 —— 安全栏：白名单外的产线参数不进实验（§3.3）。 */
    static final java.util.Set<String> ALLOWED_KNOBS = java.util.Set.of(
        "value.entryValueMin", "value.entryFundMin", "value.valuationMin", "value.entryPct",
        "value.gateDeclineQuarters", "value.classOn", "value.classCheap",
        "value.classDiv", "value.classPsMax", "value.classRoe");

    @com.jujin.freeway.ioc.annotation.Inject
    public BacktestAbility(BacktestRunService jobs, ParameterCalibrationService calibration,
                           CalibrationProposalStore proposals,
                           @com.jujin.freeway.ioc.annotation.Inject("dataRoot") Path dataRoot) {
        this.jobs = jobs;
        this.calibration = calibration;
        this.proposals = proposals;
        this.dataRoot = dataRoot;
    }

    @Override public String id() { return "backtest"; }

    @Override public String title() { return "策略回测"; }

    @Override public String whenToUse() {
        return "对某个策略（value/momentum/garp/aigu）在指定时间段跑组合回测："
            + "提交后返回 job id（异步，跑完可查），查询 job 状态与结果指标"
            + "（收益/回撤/夏普/交易次数），以及列出历史回测。分钟级任务，不要重复提交。"
            + "支持自定义评分画像：可选 profileId + profileFingerprint + params（pin 快照，扁平/per-ref，"
            + "与 factor_run/筛选同口径；提交后画像修改不影响该任务）。"
            + "另有标定实验闭环：propose_experiment（对白名单旋钮提出假设并跑对照网格）"
            + "→ read_experiment（读矩阵对比基线/候选）→ save_calibration（结论落提案"
            + "待人工审批——产线参数不会自动修改）。";
    }

    /** 计算 job / 本地提案账本无持仓副作用（并发由 single-flight + HEAVY 限流守）。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "submit_backtest".equals(toolName)
            || "propose_experiment".equals(toolName) || "save_calibration".equals(toolName);
    }

    /** submit_backtest 是计算任务；HEAVY 仍保留并发/单飞约束，不构成逐次审批理由。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "submit_backtest".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        out.add(ToolDef.builder("submit_backtest").heavy()
            .description("提交一轮组合回测（异步，分钟级）。返回 job id，稍后用 get_backtest_job 查结果。"
                + "策略: value(逆向价值)|momentum(动量)|garp|aigu。"
                + "可选自定义评分画像 profileId + profileFingerprint + params（pin 快照；params 为扁平 "
                + "{w:10} 或按 custom ref {custom:fa@1:{w:10}}，与 factor_run/筛选同口径）；"
                + "或传 strategySpecId（已保存策略规格，固定 baseStrategy/画像/参数；不能再传冲突的 "
                + "strategy/profileId/params）；"
                + "同一配置不要重复提交。")
            .param("strategy", "策略 id，缺省 momentum")
            .param("start", "开始日期 YYYY-MM-DD，缺省 2025-01-01")
            .param("end", "结束日期 YYYY-MM-DD，缺省今天")
            .param("profileId", "string", false, "可选：自定义评分画像 id（校验并 pin 快照）")
            .param("profileFingerprint", "string", false,
                "可选：画像指纹（须与 profileId 当前指纹一致）")
            .param("params", "object", false,
                "可选：自定义因子参数对象（扁平 {w:10} 或按 ref {custom:fa@1:{w:10}}）；作用于画像 custom refs")
            .param("strategySpecId", "string", false,
                "可选：已保存 StrategySpec id（固定 baseStrategy/画像 pin/参数；与 strategy/profileId/params 互斥冲突由 IAE 拒绝）")
            .timeoutMs(10_000)
            .executor(args -> {
                if (jobs == null) return "回测服务不可用";
                var p = new LinkedHashMap<String, Object>();
                if (args != null) {
                    for (String k : List.of("strategy", "start", "end", "capital", "warmupDays",
                            "profileId", "profileFingerprint", "strategySpecId")) {
                        if (args.getString(k) != null) p.put(k, args.getString(k));
                    }
                    if (args.get("params") != null) p.put("params", args.get("params"));
                }
                try {
                    var job = jobs.submit(p);
                    return "回测已提交: job id=" + job.id() + "（" + job.strategyId()
                        + " " + job.start() + "→" + job.end() + "）"
                        + "。用 get_backtest_job(id=\"" + job.id() + "\") 查询结果。";
                } catch (IllegalStateException busy) {
                    return "提交失败: " + busy.getMessage();
                } catch (IllegalArgumentException bad) {
                    return com.jujin.harness.agent.tool.ToolReply.error(
                        "提交失败: " + bad.getMessage());
                }
            })
            .build());
        out.add(ToolDef.builder("get_backtest_job")
            .description("查询回测 job（只读）：给 id 返回状态与结果指标（completed/stopped 时含收益/"
                + "回撤/夏普/交易数及 outcome 实际观察区间）；省略 id 则列出最近提交的 job（新→旧，含状态）。"
                + "异步任务：completed/stopped/failed 之前不要连续轮询，两次查询至少间隔 30 秒。"
                + "stopped 表示回撤守护提前终止，截断样本不可与全期结果直接排名。")
            .param("id", "string", false, "job id（省略=列出最近任务）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (jobs == null) return "回测服务不可用";
                String id = args != null ? args.getString("id") : null;
                if (id != null && !id.isBlank()) {
                    var job = jobs.get(id.strip());
                    if (job.isEmpty()) return "job 不存在: " + id;
                    return job.get().toJson().toString();
                }
                var list = jobs.list();
                if (list.isEmpty()) return "暂无回测 job";
                var sb = new StringBuilder();
                for (var j : list) {
                    sb.append("- ").append(j.id()).append(' ').append(j.strategyId())
                      .append(' ').append(j.start()).append("→").append(j.end())
                      .append(" [").append(j.status()).append(']');
                    if (j.result() != null && j.result().get("totalReturn") != null)
                        sb.append(" 收益 ").append(j.result().get("totalReturn"));
                    sb.append('\n');
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("submit_calibration").heavy()
            .description("提交权重网格标定（异步，格数=各旋钮取值数之积，单格=一次完整回测）。"
                + "grid 为 旋钮名→取值数组，如 {\"value.entryValueMin\":[\"45\",\"55\"]}。")
            .param("strategy", "策略 id，缺省 value")
            .param("start", "开始日期，缺省 2025-01-01")
            .param("end", "结束日期，缺省今天")
            .param("grid", "object", false, "旋钮→取值数组（JSON 对象）")
            .alwaysAsk()
            .timeoutMs(10_000)
            .executor(args -> {
                if (calibration == null) return "标定服务不可用";
                if (calibration.isRunning()) return "标定已在运行中，请等待完成";
                var grid = new LinkedHashMap<String, List<String>>();
                if (args != null && args.get("grid") instanceof JsonObject go) {
                    for (String k : go.keySet()) {
                        if (go.get(k) instanceof com.jujin.freeway.commons.json.JsonArray arr) {
                            var vals = new java.util.ArrayList<String>();
                            for (int i = 0; i < arr.size(); i++) vals.add(arr.getString(i));
                            grid.put(k, vals);
                        }
                    }
                }
                if (grid.isEmpty()) return "grid 参数缺失（旋钮→取值数组）";
                try {
                    String id = calibration.submitAsync(
                        args.getString("strategy") != null ? args.getString("strategy") : "value",
                        args.getString("start") != null ? args.getString("start") : "2025-01-01",
                        args.getString("end") != null ? args.getString("end")
                            : com.jujin.harness.market.TimeUtils.nowCn().toString(),
                        1_000_000, grid);
                    return "标定已提交: id=" + id + "（" + grid.size() + " 个旋钮）。"
                        + "完成后矩阵落盘 outputs/backtest/calibration/" + id + "/matrix.json";
                } catch (IllegalStateException | IllegalArgumentException e) {
                    return "提交失败: " + e.getMessage();
                }
            })
            .build());

        // ── 标定实验闭环（C3，agent-autonomy-design §3.3）─────────
        out.add(ToolDef.builder("propose_experiment")
            .description("对单个标定旋钮提出假设并跑对照网格（当前值 vs 提议值，含基线格）。"
                + "仅限白名单旋钮（value.entryValueMin/entryFundMin/valuationMin/entryPct/"
                + "gateDeclineQuarters/classOn/classCheap/classDiv/classPsMax/classRoe）。"
                + "返回 experiment id，完成后用 read_experiment 读矩阵。")
            .param("strategy", "策略 id，缺省 value")
            .param("knob", "白名单旋钮名")
            .param("proposed_value", "提议值")
            .param("hypothesis", "假设：为什么这个改动会改善（一句话）")
            .param("start", "开始日期，缺省 2025-01-01")
            .param("end", "结束日期，缺省今天")
            .timeoutMs(10_000)
            .executor(args -> {
                if (calibration == null) return "标定服务不可用";
                if (calibration.isRunning()) return "标定已在运行中，请等待完成";
                String knob = args != null ? args.getString("knob") : null;
                String proposed = args != null ? args.getString("proposed_value") : null;
                if (knob == null || proposed == null || proposed.isBlank())
                    return "knob 与 proposed_value 必填";
                if (!ALLOWED_KNOBS.contains(knob))
                    return "旋钮不在白名单内: " + knob + "（允许: " + ALLOWED_KNOBS + "）";
                String current = System.getProperty(knob);
                List<String> values = current != null && !current.isBlank()
                    ? List.of(current, proposed) : List.of(proposed);
                var grid = Map.of(knob, values);
                try {
                    String id = calibration.submitAsync(
                        args.getString("strategy") != null ? args.getString("strategy") : "value",
                        args.getString("start") != null ? args.getString("start") : "2025-01-01",
                        args.getString("end") != null ? args.getString("end")
                            : com.jujin.harness.market.TimeUtils.nowCn().toString(),
                        1_000_000, grid);
                    return "实验已提交: id=" + id + "\n旋钮: " + knob
                        + "  当前值: " + (current != null ? current : "（未设置，仅跑提议值）")
                        + "  提议值: " + proposed
                        + "\n完成后 read_experiment(id=\"" + id + "\") 对比基线与候选格。";
                } catch (IllegalStateException | IllegalArgumentException e) {
                    return "提交失败: " + e.getMessage();
                }
            })
            .build());
        out.add(ToolDef.builder("read_experiment")
            .description("读标定实验矩阵：每格旋钮值→指标（收益/回撤/夏普/胜率/交易数），"
                + "含基线格与最优格对比。矩阵落盘后跨重启可读。")
            .param("id", "experiment id（propose_experiment/submit_calibration 返回）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String id = args != null ? args.getString("id") : null;
                if (id == null || id.isBlank()) return "id 参数缺失";
                if (!id.strip().matches("[A-Za-z0-9-]+")) return "非法 id（防路径注入）: " + id;
                var f = dataRoot.resolve("outputs/backtest/calibration").resolve(id.strip())
                    .resolve("matrix.json");
                if (!Files.isRegularFile(f)) {
                    if (calibration != null && calibration.isRunning())
                        return "实验仍在运行中，请稍后再读";
                    return "矩阵不存在: " + id + "（未完成或 id 有误）";
                }
                try {
                    var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                        Files.readString(f, StandardCharsets.UTF_8));
                    if (obj == null) return "矩阵 JSON 解析失败: " + id;
                    return formatMatrix(obj);
                } catch (Exception e) {
                    return "读取失败: " + e.getMessage();
                }
            })
            .build());
        out.add(ToolDef.builder("save_calibration")
            .description("把实验结论落成标定提案（status=proposed，待人工审批）。"
                + "产线参数不会自动修改——提案经审批后才可能采纳。")
            .param("matrix_id", "实验 id（read_experiment 读过的那个）")
            .param("knob", "提案旋钮名（须在白名单内）")
            .param("proposed_value", "提议采纳的旋钮值")
            .param("conclusion", "结论：矩阵证据为什么支持（或不支持）这个改动")
            .timeoutMs(5_000)
            .executor(args -> {
                if (proposals == null) return "提案账本不可用";
                String matrixId = args != null ? args.getString("matrix_id") : null;
                String knob = args != null ? args.getString("knob") : null;
                String proposed = args != null ? args.getString("proposed_value") : null;
                String conclusion = args != null ? args.getString("conclusion") : null;
                if (matrixId == null || knob == null || proposed == null || proposed.isBlank())
                    return "matrix_id / knob / proposed_value 必填";
                if (!matrixId.strip().matches("[A-Za-z0-9-]+")) return "非法 matrix_id（防路径注入）";
                if (!ALLOWED_KNOBS.contains(knob))
                    return "旋钮不在白名单内: " + knob;
                var f = dataRoot.resolve("outputs/backtest/calibration").resolve(matrixId.strip())
                    .resolve("matrix.json");
                if (!Files.isRegularFile(f)) return "矩阵不存在: " + matrixId;
                try {
                    var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                        Files.readString(f, StandardCharsets.UTF_8));
                    if (obj == null) return "矩阵 JSON 解析失败: " + matrixId;
                    var arr = obj.getArray("rows");
                    Map<String, Object> baseline = null, candidate = null;
                    String current = System.getProperty(knob);
                    if (arr != null) {
                        for (int i = 0; i < arr.size(); i++) {
                            var cell = arr.getObject(i);
                            if (cell == null) continue;
                            var knobs = cell.get("knobs") instanceof JsonObject ko ? ko : null;
                            String v = knobs != null ? knobs.getString(knob) : null;
                            var metrics = cell.get("metrics") instanceof JsonObject mo ? mo.toMap() : null;
                            if (current != null && v != null && v.equals(current) && baseline == null)
                                baseline = metrics;
                            if (v != null && v.equals(proposed) && candidate == null)
                                candidate = metrics;
                        }
                    }
                    if (candidate == null)
                        return "矩阵中没有提议值 " + proposed + " 的格子——提案值须与实验网格一致";
                    String id = proposals.propose(
                        obj.getString("strategyId") != null ? obj.getString("strategyId") : "value",
                        knob, current, proposed, conclusion, matrixId, baseline, candidate);
                    return "提案已落账: id=" + id + "（status=proposed，待人工审批）\n"
                        + "基线格指标: " + (baseline != null ? baseline : "（当前值不在网格中，无基线）")
                        + "\n候选格指标: " + candidate
                        + "\n结论: " + (conclusion != null ? conclusion : "（未填）");
                } catch (Exception e) {
                    return "落账失败: " + e.getMessage();
                }
            })
            .build());
        return List.copyOf(out);
    }

    /** 矩阵 → 紧凑文本（每格一行 knobs→关键指标 + 最优格标注）。 */
    private static String formatMatrix(com.jujin.freeway.commons.json.JsonObject obj) {
        var sb = new StringBuilder();
        sb.append("标定 ").append(obj.getString("strategyId")).append(' ')
          .append(obj.getString("start")).append("→").append(obj.getString("end"))
          .append("（格 ").append(obj.getInt("ok") != null ? obj.getInt("ok") : "?")
          .append('/').append(obj.getInt("cells") != null ? obj.getInt("cells") : "?")
          .append(" 成功）\n");
        var arr = obj.getArray("rows");
        if (arr == null || arr.isEmpty()) return sb.append("（矩阵无数据行——查原始 matrix.json）").toString();
        double best = -Double.MAX_VALUE;
        int bestIdx = -1;
        var rows = new ArrayList<String>();
        for (int i = 0; i < arr.size(); i++) {
            var cell = arr.getObject(i);
            if (cell == null) continue;
            var line = new StringBuilder();
            if (cell.getString("error") != null) {
                line.append("  [失败] ").append(cell.get("knobs")).append(": ").append(cell.getString("error"));
            } else {
                var m = cell.get("metrics") instanceof JsonObject mo ? mo : null;
                Double ret = m != null ? m.getDouble("totalReturn") : null;
                line.append("  ").append(cell.get("knobs")).append(" → ");
                if (ret != null) {
                    line.append("收益 ").append(String.format("%+.2f%%", ret * 100));
                    if (ret > best) { best = ret; bestIdx = rows.size(); }
                    var dd = m.get("maxDrawdown");
                    if (dd != null) line.append(" 回撤 ").append(dd);
                    var sp = m.get("sharpe");
                    if (sp != null) line.append(" 夏普 ").append(sp);
                    var tr = m.get("trades");
                    if (tr != null) line.append(" 交易 ").append(tr);
                } else {
                    line.append(m != null ? m.toString() : "无指标");
                }
            }
            rows.add(line.toString());
        }
        for (int i = 0; i < rows.size(); i++) {
            sb.append(i == bestIdx ? " ★" : "").append(rows.get(i)).append('\n');
        }
        if (bestIdx >= 0) sb.append("★ = 收益最优格\n");
        return sb.toString();
    }
}
