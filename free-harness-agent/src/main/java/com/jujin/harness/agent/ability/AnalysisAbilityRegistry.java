package com.jujin.harness.agent.ability;

import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分析能力池 — 与 {@link AbilityRegistry}（工具池）并列，同构纪律：
 * contribute 注册、重复 id 启动即抛、require fail-fast。
 */
public final class AnalysisAbilityRegistry {

    private final Map<String, AnalysisAbility> abilities;

    @Inject
    public AnalysisAbilityRegistry(List<AnalysisAbility> contributed) {
        var map = new LinkedHashMap<String, AnalysisAbility>();
        for (var a : contributed) {
            if (a == null || a.id() == null || a.id().isBlank()) {
                throw new IllegalArgumentException("AnalysisAbility id is required");
            }
            if (map.putIfAbsent(a.id(), a) != null) {
                throw new IllegalArgumentException("Duplicate analysis ability id: " + a.id());
            }
        }
        this.abilities = Map.copyOf(map);
    }

    public List<AnalysisAbility> all() { return List.copyOf(abilities.values()); }

    /** 按 id 取（fail-fast——AgentSpec/门面写错 id 是装配错误）。 */
    public AnalysisAbility require(String id) {
        var a = abilities.get(id);
        if (a == null) throw new IllegalArgumentException("Unknown analysis ability: " + id);
        return a;
    }

    /** 宽松查找：兼容裸角色名（fundamentals）与全 id（analyst-fundamentals）。 */
    public AnalysisAbility findFlexible(String idOrRole) {
        if (idOrRole == null || idOrRole.isBlank()) return null;
        String s = idOrRole.strip().toLowerCase();
        var direct = abilities.get(s.startsWith("analyst-") ? s : "analyst-" + s);
        if (direct != null) return direct;
        for (var a : abilities.values())
            if (a.title().equals(idOrRole.strip())) return a;
        return null;
    }
}
