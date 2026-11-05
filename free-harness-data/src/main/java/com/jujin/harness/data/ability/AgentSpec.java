package com.jujin.harness.data.ability;

import java.util.List;
import java.util.Set;

/**
 * Agent = 从能力池里选出的组合 —— 不是容器，是选择结果（概念表 M:N with Ability）。
 *
 * <p>record 即"选择"本身：选中哪些 ability id、排除哪些具体工具。
 * 不可变、可序列化（后续可落 agents.json）；第一个实例是诊断管线的
 * {@code research-manager}（market-data + web-research + mcp-external）。
 *
 * @param id          agent 标识（日志/观测/未来多 agent 扩展）
 * @param title       人类可读名称
 * @param abilityIds  选中能力（顺序即工具面顺序）
 * @param deniedTools 排除的具体工具名（在选中能力内再收窄视野）
 */
public record AgentSpec(String id, String title, List<String> abilityIds, Set<String> deniedTools) {

    public AgentSpec {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("AgentSpec id required");
        abilityIds = abilityIds == null ? List.of() : List.copyOf(abilityIds);
        deniedTools = deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
    }

    public static AgentSpec of(String id, String title, List<String> abilityIds) {
        return new AgentSpec(id, title, abilityIds, Set.of());
    }

    /** 是否排除某工具（选择结果的收窄视野）。 */
    public boolean denies(String toolName) {
        return deniedTools.contains(toolName);
    }
}
