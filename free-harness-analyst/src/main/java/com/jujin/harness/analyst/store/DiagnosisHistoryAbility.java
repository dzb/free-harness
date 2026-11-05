package com.jujin.harness.analyst.store;

import com.jujin.harness.data.Market;
import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.tools.ToolDef;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 诊断历史能力 — 把当日已缓存的诊断结果作为工具暴露。
 *
 * <p>chat 里"600519 之前诊过吗/诊断结果是什么"直接读缓存返回，不触发重跑；
 * 缓存没有时工具明说"未诊断过"，由 LLM 引导用户发起诊断。
 *
 * <p>驻 analyst 模块：依赖 {@link DiagnosisStoreV2}（data 不依赖 analyst）。
 * 本能力只读。
 */
public final class DiagnosisHistoryAbility implements Ability {

    private final DiagnosisStoreV2 store;

    @com.jujin.freeway.ioc.annotation.Inject
    public DiagnosisHistoryAbility(DiagnosisStoreV2 store) {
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
            .description("查询一只股票最近一次已缓存的诊断结果（当日/近期）。不会发起新诊断。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 参数缺失";
                String norm = com.jujin.harness.data.TickerNormalizer.normalize(
                    code.trim(), Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                Optional<Map<String, Object>> diag = store.loadLatest(norm, Market.CN, "trend");
                if (diag.isEmpty()) return norm + " 近期未诊断过 — 请用户直接输入股票代码发起诊断";
                return format(diag.get());
            })
            .build());
    }

    /** 诊断记录 → 可读摘要（与 chat 里的格式化保持同一字段口径）。 */
    private static String format(Map<String, Object> diag) {
        var sb = new StringBuilder();
        sb.append("股票：").append(diag.get("name")).append(" (").append(diag.get("code")).append(")\n");
        sb.append("诊断日期：").append(diag.get("date")).append("\n");
        sb.append("决策：").append(diag.get("decision")).append("\n");
        sb.append("置信度：").append(diag.get("confidence")).append("%\n");
        Object position = diag.get("position");
        if (position instanceof Number n && n.intValue() > 0) {
            sb.append("建议仓位：").append(n.intValue()).append("%\n");
        }
        Object reasoning = diag.get("reasoning");
        if (reasoning instanceof String s && !s.isBlank()) {
            sb.append("\n诊断摘要：").append(s.length() > 400 ? s.substring(0, 400) + "…" : s).append('\n');
        }
        return sb.toString();
    }
}
