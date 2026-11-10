package com.jujin.harness.agent.ability;

import com.jujin.harness.agent.tool.ToolDef;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * 能力池 — Harness 的持有物（概念表：Harness 持有能力池 ×1）。
 *
 * <p>注册：各模块 {@code b.contribute(Ability.class).add(XxxAbility.class)}
 * （仿 {@code StrategyPluginRegistry} 的容器注入模式，重复 id 启动即抛）。
 * 消费：{@link #resolve(AgentSpec, Ability.Bindings)} 把"选择结果"变成工具面。
 *
 * <p>同名工具先注册者胜（cindy 决策，防冒名顶替）；被选能力缺失 → 抛异常
 * （AgentSpec 写错 id 是装配错误，fail-fast 优于静默缩视野）。
 */
public final class AbilityRegistry {

    /** resolve 的产物 — 一个 agent 本次运行的完整工具面。 */
    public record ToolFace(AgentSpec spec, List<ToolDef> tools, List<Ability> sources,
                           Map<String, Ability> toolOwners) {

        /** 按名找工具（dispatch 用）。 */
        public ToolDef tool(String name) {
            for (ToolDef t : tools) if (t.name().equals(name)) return t;
            return null;
        }

        /** 工具的声明能力（审批策略单一真源——审批归 owner 管辖）。 */
        public Ability ownerOf(String toolName) {
            return toolOwners.get(toolName);
        }
    }

    private final Map<String, Ability> abilities;

    @Inject
    public AbilityRegistry(List<Ability> contributed) {
        var map = new LinkedHashMap<String, Ability>();
        for (var a : contributed) {
            if (a == null || a.id() == null || a.id().isBlank()) {
                throw new IllegalArgumentException("Ability id is required");
            }
            if (map.putIfAbsent(a.id(), a) != null) {
                throw new IllegalArgumentException("Duplicate ability id: " + a.id());
            }
        }
        this.abilities = Map.copyOf(map);
    }

    public List<Ability> all() { return List.copyOf(abilities.values()); }

    public Ability require(String id) {
        var a = abilities.get(id);
        if (a == null) throw new IllegalArgumentException("Unknown ability: " + id);
        return a;
    }

    /**
     * 把 AgentSpec（选择结果）解析成本次运行的工具面。
     *
     * <p>同名工具先注册者胜；{@code spec.deniedTools()} 在解析时剔除。
     * 空工具面合法（纯指令 agent）。
     */
    public ToolFace resolve(AgentSpec spec, Ability.Bindings run) {
        var tools = new ArrayList<ToolDef>();
        var sources = new ArrayList<Ability>();
        var owners = new LinkedHashMap<String, Ability>();
        var seen = new HashSet<String>();
        for (String abilityId : spec.abilityIds()) {
            Ability a = abilities.get(abilityId);
            if (a == null) throw new IllegalArgumentException(
                "AgentSpec [" + spec.id() + "] 引用未知能力: " + abilityId);
            sources.add(a);
            for (ToolDef t : a.tools(run)) {
                if (spec.denies(t.name())) continue;
                if (seen.add(t.name())) {
                    tools.add(t);
                    owners.put(t.name(), a);
                }
            }
        }
        return new ToolFace(spec, List.copyOf(tools), List.copyOf(sources), Map.copyOf(owners));
    }
}
