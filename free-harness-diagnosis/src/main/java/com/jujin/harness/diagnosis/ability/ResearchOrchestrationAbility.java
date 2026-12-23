package com.jujin.harness.diagnosis.ability;
import com.jujin.harness.diagnosis.role.RoleCatalog;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AnalysisAbilityRegistry;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolErrorClassifier;
import com.jujin.harness.agent.tool.ToolErrorKind;
import com.jujin.harness.agent.tool.ToolReply;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 研究编排能力 — manager 的"定向追问"门面（路线 B 阶段 2 的关键一跳）。
 *
 * <p>把"向某分析师追问"包装成 LLM 工具 {@code ask_analyst}：研究经理在综合阶段
 * 发现矛盾/缺口时，带着具体问题重新唤起对应分析师——固定 DAG 做不到的定向追问。
 *
 * <p>预算：每次诊断最多 {@value #MAX_ASKS} 次追问（tools(Bindings) 每轮诊断
 * 调用一次，闭包内的计数器即 per-run 预算）；SSE 发合成节点事件
 * {@code ask_<role>}（前端按通用 node/status 消费，零改动）。
 * 追问同样过 ToolRuntime（readOnly → 自动放行，循环守卫照记）。
 */
public final class ResearchOrchestrationAbility implements Ability {

    /** 每次诊断的追问上限 — 深度换成本的旋钮。 */
    public static final int MAX_ASKS = 3;

    private final AnalysisAbilityRegistry analysts;

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchOrchestrationAbility(AnalysisAbilityRegistry analysts) {
        this.analysts = analysts;
    }

    @Override public String id() { return "orchestration"; }

    @Override public String title() { return "研究编排"; }

    @Override public String whenToUse() {
        return "向特定分析师定向追问：发现报告间矛盾需要裁决、某个结论需要该维度专家确认时。"
            + "每次诊断限 " + MAX_ASKS + " 次——先想清楚问什么，一次问透。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        AtomicInteger budget = new AtomicInteger(MAX_ASKS);
        var listener = run.get("listener", DiagnosisEvent.Listener.class);
        @SuppressWarnings("unchecked")
        var reports = (java.util.Map<String, String>) run.get("reports");
        String styleCtx = run.get("styleCtx", String.class);
        String marketLabel = run.get("marketLabel", String.class);

        ToolDef ask = ToolDef.builder("ask_analyst")
            .description("向指定分析师带着具体问题定向追问（其原报告在上下文里）。"
                + "role: analyst_technical|analyst_fundamentals|analyst_sentiment|analyst_news|analyst_policy|analyst_lockup|analyst_hot_money。"
                + "问题要有指向——验证假设/裁决矛盾/量化影响；不要问'再分析一遍'。")
            .param("role", "分析师维度: analyst_technical|analyst_fundamentals|analyst_sentiment|analyst_news|analyst_policy|analyst_lockup|analyst_hot_money")
            .param("question", "具体追问（一句话，有指向）")
            .readOnly().timeoutMs(120_000)
            .executor(args -> {
                if (args == null) return ToolReply.error("参数缺失", ToolErrorKind.MISSING_ARGUMENT);
                if (budget.decrementAndGet() < 0) {
                    return ToolReply.error("追问预算已用完（每次诊断最多 " + MAX_ASKS + " 次）— "
                        + "请基于已有信息综合并直接给出结论", ToolErrorKind.OTHER);
                }
                String roleKey = args.getString("role");
                String question = args.getString("question");
                var analyst = analysts.findFlexible(roleKey);
                if (analyst == null) return ToolReply.error("未知分析师维度: " + roleKey
                    + "（可选: analyst_technical|analyst_fundamentals|analyst_sentiment|analyst_news|analyst_policy|analyst_lockup|analyst_hot_money）",
                    ToolErrorKind.INVALID_ARGUMENT);
                if (question == null || question.isBlank()) {
                    return ToolReply.error("question 参数缺失", ToolErrorKind.MISSING_ARGUMENT);
                }

                String askNode = "ask_" + analyst.id().substring("analyst_".length());
                String label = labelOf(analyst.id());
                emit(listener, DiagnosisEvent.start(askNode, label, 52));

                String answer;
                try {
                    answer = analyst.analyze(question.strip(),
                        reports != null ? reports.get(analyst.id()) : null,
                        Ability.Bindings.of(Map.of(
                            "styleCtx", styleCtx != null ? styleCtx : "",
                            "marketLabel", marketLabel != null ? marketLabel : "")));
                } catch (Exception e) {
                    emit(listener, DiagnosisEvent.error(askNode, label, 52, e.getMessage()));
                    return ToolReply.error("追问失败: " + e.getMessage(),
                        ToolErrorClassifier.classify(e));
                }
                emit(listener, DiagnosisEvent.done(askNode, label, 55, "neutral",
                    answer.length() > 120 ? answer.substring(0, 120) + "…" : answer));
                return ToolReply.ok(answer);
            })
            .build();
        return List.of(ask);
    }

    private static void emit(DiagnosisEvent.Listener listener, DiagnosisEvent e) {
        if (listener != null) {
            try { listener.onEvent(e); } catch (Exception ignored) { }
        }
    }

    private static String labelOf(String abilityId) {
        // 分析型能力的 id = 角色 id 本身（analyst_technical，RoleCatalog 真源）。
        // 旧实现 "role_" + replace("analyst-", "") 是 hyphen 时代的残留——对下划线
        // id 双重错配，equals 永假，追问事件 label 恒为"追问"（审计 2026-11-18 P3）。
        for (var entry : AnalystRegistry.ALL)
            if (entry.role().equals(abilityId)) return "追问·" + entry.label();
        return "追问";
    }
}
