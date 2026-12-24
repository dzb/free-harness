package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.service.UniverseFilter;
import com.jujin.harness.strategy.StockScore;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * 批量策略评分筛选：读取 batch score 文件，筛 momentum / aigu 候选。
 *
 * <p>aiguScore 只是候选排序，不是 AIGU 触发/否决结论；AIGU 结果必须再对
 * 候选调用 aigu_diagnose 做二次确认。
 */
public final class StrategyScreenAbility implements Ability {

    private final BatchDiagnosisService batches;

    @Inject
    public StrategyScreenAbility(BatchDiagnosisService batches) {
        this.batches = batches;
    }

    @Override public String id() { return "strategy-screen"; }
    /** 本地评分筛选只读；HEAVY 用于限并发，不应拦在审批。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "screen_strategy".equals(toolName);
    }
    @Override public String title() { return "策略评分筛选"; }
    @Override public String whenToUse() {
        return "用户要找动量强势股、AIGU 候选、按策略评分筛选全市场时使用；"
            + "AIGU 候选必须再用 aigu_diagnose 二次确认。";
    }

    @Override public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("screen_strategy").heavy()
            .description("**按批量策略评分筛全市场：动量 momentum / 艾古 aigu**。"
                + "自动选择最近一个有评分文件的日期（跳过空日期/失败批次），按 score 与 coverage 过滤；"
                + "AIGU 结果必须再对候选调用 aigu_diagnose 确认。输出评分日期、staleDays、"
                + "覆盖率、缺失因子；评分滞后时仍返回候选并明确标注，不会静默冒充最新。"
                + "支持 minScore、minCoverage、date、limit。")
            .param("strategy", "string", false, "momentum|aigu（默认 momentum）")
            .param("minScore", "number", false, "最低策略分（默认 60）")
            .param("minCoverage", "number", false, "最低评分覆盖度 0–1（默认 0）")
            .param("date", "string", false, "评分日期 YYYY-MM-DD；缺省取最新 batch")
            .param("limit", "integer", false, "返回条数（默认 10，上限 20）")
            .readOnly().timeoutMs(15_000)
            .executor(args -> screen(args))
            .build());
    }

    private String screen(JsonObject args) {
        if (batches == null) return "批量评分服务不可用";
        String strategy = args != null && args.getString("strategy") != null
            ? args.getString("strategy").strip().toLowerCase() : "momentum";
        if (!"momentum".equals(strategy) && !"aigu".equals(strategy)) {
            return "strategy 只支持 momentum / aigu";
        }
        double minScore = args != null && args.getDouble("minScore") != null
            ? args.getDouble("minScore") : 60.0;
        double minCoverage = args != null && args.getDouble("minCoverage") != null
            ? args.getDouble("minCoverage") : 0.0;
        if (minCoverage > 1) minCoverage /= 100.0;
        int limit = args != null && args.getInt("limit") != null
            ? Math.max(1, Math.min(20, args.getInt("limit"))) : 10;
        LocalDate date;
        boolean dateFallback = false;
        try {
            String rawDate = args != null ? args.getString("date") : null;
            if (rawDate != null && !rawDate.isBlank()) {
                date = LocalDate.parse(rawDate.trim());
                if (batches.queryScores(date, 0, strategy).isEmpty()) {
                    var latest = batches.latestScoreDate(strategy);
                    return "指定日期 " + date + " 没有 " + strategy + " 评分"
                        + latest.map(d -> "；最近可用日期=" + d).orElse("；本地暂无评分文件")
                        + "。不静默改用其它日期。";
                }
            } else {
                var latest = batches.latestScoreDate(strategy);
                date = latest.orElseGet(() -> batches.getLastStatus().date());
                dateFallback = latest.isPresent()
                    && !date.equals(batches.getLastStatus().date());
            }
        } catch (Exception e) {
            return "无法确定评分日期: " + e.getMessage();
        }
        List<StockScore> rows;
        try {
            rows = batches.queryScores(date, 0, strategy);
        } catch (Exception e) {
            return "读取批量评分失败: " + e.getMessage();
        }
        if (rows.isEmpty()) {
            return "没有 " + date + " 的 " + strategy + " 批量评分；先检查 batch_score 是否完成。";
        }
        var hits = new ArrayList<StockScore>();
        for (var s : rows) {
            if (s.compositeFor(strategy) < minScore) continue;
            double cov = s.scoreCoverage().getOrDefault(strategy, 0.0);
            if (cov < minCoverage) continue;
            if (UniverseFilter.isStStock(s.name())) continue;
            hits.add(s);
        }
        hits.sort(java.util.Comparator.comparingDouble(
            (StockScore s) -> s.compositeFor(strategy)).reversed());
        if (hits.isEmpty()) {
            return "无符合条件：" + strategy + " score>=" + minScore
                + ", coverage>=" + minCoverage + "（评分日期 " + date + "）";
        }
        long stale = Math.max(0, ChronoUnit.DAYS.between(date, TimeUtils.nowCn()));
        boolean isStale = stale > 1;
        var sb = new StringBuilder();
        if (isStale) {
            sb.append("⚠ 评分滞后：最近评分日期 ").append(date)
              .append("，距今天 ").append(stale).append(" 天；以下仅为历史评分候选，")
              .append("需先确认 batch_score 是否运行。\n");
        }
        sb.append("策略筛选 strategy=").append(strategy)
          .append(" 评分日期=").append(date)
          .append(" staleDays=").append(stale)
          .append(dateFallback ? "（已自动回退到最近有评分日期）" : "")
          .append("：\n");
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            var s = hits.get(i);
            sb.append(s.code()).append(' ').append(s.name())
              .append(" score=").append(String.format(java.util.Locale.ROOT, "%.1f", s.compositeFor(strategy)))
              .append(" coverage=").append(String.format(java.util.Locale.ROOT, "%.1f%%",
                  s.scoreCoverage().getOrDefault(strategy, 0.0) * 100))
              .append(" missing=").append(s.missingFactors().getOrDefault(strategy, List.of()))
              .append('\n');
        }
        sb.append("source=batch_score asOf=").append(date)
          .append("; AIGU 分数不是触发结论");
        if ("aigu".equals(strategy)) {
            sb.append("，请对前 ").append(Math.min(limit, hits.size()))
              .append(" 只调用 aigu_diagnose 做触发/否决二次确认。 ");
        }
        return sb.toString();
    }
}
