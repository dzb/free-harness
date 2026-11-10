package com.jujin.harness.agent.ability;

import java.util.List;
import java.util.Set;

/**
 * Agent = 从能力池里选出的组合 —— 不是容器，是选择结果（概念表 M:N with Ability）。
 *
 * <p>record 即"选择"本身：选中哪些 ability id、排除哪些具体工具、
 * 以及 TaskContract（objective/successCriteria——agent "如何不跑偏"的骨架，
 * Tianshu TaskContract 精髓；约束自由循环的行为边界）。
 * 不可变、可序列化（后续可落 agents.json）；第一个实例是诊断管线的
 * {@code research-manager}（market-data + web-research + mcp-external）。
 *
 * @param id              agent 标识（日志/观测/未来多 agent 扩展）
 * @param title           人类可读名称
 * @param abilityIds      选中能力（顺序即工具面顺序）
 * @param deniedTools     排除的具体工具名（在选中能力内再收窄视野）
 * @param objective       本次 agent 运行的目标声明（TaskContract：防止 agent 跑偏）
 * @param successCriteria 完成判据——agent 据此判断何时收敛（TaskContract）
 */
public record AgentSpec(String id, String title, List<String> abilityIds, Set<String> deniedTools,
                        String objective, String successCriteria) {

    public AgentSpec {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("AgentSpec id required");
        abilityIds = abilityIds == null ? List.of() : List.copyOf(abilityIds);
        deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
        objective = objective == null ? "" : objective.strip();
        successCriteria = successCriteria == null ? "" : successCriteria.strip();
    }

    public static AgentSpec of(String id, String title, List<String> abilityIds) {
        return new AgentSpec(id, title, abilityIds, Set.of(), "", "");
    }

    public static AgentSpec of(String id, String title, List<String> abilityIds,
                               String objective, String successCriteria) {
        return new AgentSpec(id, title, abilityIds, Set.of(), objective, successCriteria);
    }

    /** 是否排除某工具（选择结果的收窄视野）。 */
    public boolean denies(String toolName) {
        return deniedTools.contains(toolName);
    }
}
