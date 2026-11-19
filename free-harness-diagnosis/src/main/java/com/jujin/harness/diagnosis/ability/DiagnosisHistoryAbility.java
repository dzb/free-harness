package com.jujin.harness.diagnosis.ability;
import com.jujin.harness.diagnosis.store.DiagnosisSummaryFormatter;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;

import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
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

    @com.jujin.freeway.ioc.annotation.Inject
    public DiagnosisHistoryAbility(JsonlDiagnosisStore store,
                                   com.jujin.harness.diagnosis.experience.ExperienceLoop experience) {
        this.experience = experience;
        this.store = store;
    }

    @Override public String id() { return "diagnosis-history"; }

    @Override public String title() { return "诊断历史"; }

    @Override public String whenToUse() {
        return "查询某股票当日已缓存的诊断结果（决策/置信度/仓位/摘要），不重新诊断。"
            + "缓存没有时如实回答未诊断过，并引导用户输入股票代码发起诊断。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("get_latest_diagnosis")
            .description("查询最近一次已缓存的诊断结果（可能非当日，须向用户标注日期）。不会发起新诊断；要当日结论请重新诊断。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 参数缺失";
                String norm = com.jujin.harness.market.TickerNormalizer.normalize(
                    code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                // 在途优先：正在跑的诊断还没落账本，直接说"未诊断过"会误导用户重复发起
                var started = com.jujin.harness.diagnosis.DiagnosisInFlight
                    .startedAtMs(Market.CN.name(), norm);
                if (started.isPresent()) {
                    long elapsed = Math.max(0, System.currentTimeMillis() - started.getAsLong());
                    return "{\"state\":\"running\",\"code\":\"" + norm + "\""
                        + ",\"startedAt\":" + started.getAsLong()
                        + ",\"elapsedMs\":" + elapsed
                        + ",\"hint\":\"诊断仍在进行中（约 2–5 分钟），稍后再查\"}";
                }
                Optional<Map<String, Object>> diag = store.loadLatest(norm, Market.CN, "trend");
                if (diag.isEmpty()) return norm + " 近期未诊断过 — 请用户直接输入股票代码发起诊断";
                return format(diag.get());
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
            .build());
    }

    /** 诊断记录 → 可读摘要（单一口径 = DiagnosisSummaryFormatter）。 */
    private static String format(Map<String, Object> diag) {
        return DiagnosisSummaryFormatter.format(diag, 400);
    }
}
