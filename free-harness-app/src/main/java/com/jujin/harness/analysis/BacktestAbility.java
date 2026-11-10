package com.jujin.harness.analysis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测能力 — Harness"实验执行器"的 agent 工具面（Job 模式：提交→轮询→读结果）。
 *
 * <p>审批：提交/查询计算 job 无持仓副作用 → autoAllow 放行；
 * {@link BacktestGuard} single-flight 串行化兜底（资源竞争由守卫管，不由审批管）。
 *
 * <p>驻 app 模块：依赖 {@link BacktestJobService}（引擎编排只在 app 可见）。
 */
public final class BacktestAbility implements Ability {

    private final BacktestJobService jobs;
    private final WeightCalibrationService calibration;

    @com.jujin.freeway.ioc.annotation.Inject
    public BacktestAbility(BacktestJobService jobs, WeightCalibrationService calibration) {
        this.jobs = jobs;
        this.calibration = calibration;
    }

    @Override public String id() { return "backtest"; }

    @Override public String title() { return "策略回测"; }

    @Override public String whenToUse() {
        return "对某个策略（value/momentum/garp/aigu）在指定时间段跑组合回测："
            + "提交后返回 job id（异步，跑完可查），查询 job 状态与结果指标"
            + "（收益/回撤/夏普/交易次数），以及列出历史回测。分钟级任务，不要重复提交。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        out.add(ToolDef.builder("submit_backtest")
            .description("提交一轮组合回测（异步）。返回 job id，稍后用 get_backtest_job 查结果。"
                + "策略: value(逆向价值)|momentum(动量)|garp|aigu。")
            .param("strategy", "策略 id，缺省 momentum")
            .param("start", "开始日期 YYYY-MM-DD，缺省 2025-01-01")
            .param("end", "结束日期 YYYY-MM-DD，缺省今天")
            .timeoutMs(10_000)
            .executor(args -> {
                if (jobs == null) return "回测服务不可用";
                var p = new LinkedHashMap<String, Object>();
                if (args != null) {
                    for (String k : List.of("strategy", "start", "end", "capital", "warmupDays")) {
                        if (args.getString(k) != null) p.put(k, args.getString(k));
                    }
                }
                try {
                    var job = jobs.submit(p);
                    return "回测已提交: job id=" + job.id() + "（" + job.strategyId()
                        + " " + job.start() + "→" + job.end() + "）"
                        + "。用 get_backtest_job(id=\"" + job.id() + "\") 查询结果。";
                } catch (IllegalStateException busy) {
                    return "提交失败: " + busy.getMessage();
                }
            })
            .build());
        out.add(ToolDef.builder("get_backtest_job")
            .description("查询回测 job 的状态与结果指标（completed 时含收益/回撤/夏普/交易数）。")
            .param("id", "job id（submit_backtest 返回）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (jobs == null) return "回测服务不可用";
                String id = args != null ? args.getString("id") : null;
                if (id == null || id.isBlank()) return "id 参数缺失";
                var job = jobs.get(id.strip());
                if (job.isEmpty()) return "job 不存在: " + id;
                return job.get().toJson().toString();
            })
            .build());
        out.add(ToolDef.builder("list_backtest_jobs")
            .description("列出最近提交的回测 job（新→旧，含状态）。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (jobs == null) return "回测服务不可用";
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
        out.add(ToolDef.builder("submit_calibration")
            .description("提交权重网格标定（异步，格数=各旋钮取值数之积，单格=一次完整回测）。"
                + "grid 为 旋钮名→取值数组，如 {\"value.entryValueMin\":[\"45\",\"55\"]}。")
            .param("strategy", "策略 id，缺省 value")
            .param("start", "开始日期，缺省 2025-01-01")
            .param("end", "结束日期，缺省今天")
            .param("grid", "object", false, "旋钮→取值数组（JSON 对象）")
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
                            : java.time.LocalDate.now().toString(),
                        1_000_000, grid);
                    return "标定已提交: id=" + id + "（" + grid.size() + " 个旋钮）。"
                        + "完成后矩阵落盘 outputs/backtest/calibration/" + id + "/matrix.json";
                } catch (IllegalStateException | IllegalArgumentException e) {
                    return "提交失败: " + e.getMessage();
                }
            })
            .build());
        return List.copyOf(out);
    }
}
