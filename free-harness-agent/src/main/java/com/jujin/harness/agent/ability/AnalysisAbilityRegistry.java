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

    private final java.util.function.Supplier<List<AnalysisAbility>> contributedSupplier;
    private volatile Map<String, AnalysisAbility> abilities;

    @Inject
    public AnalysisAbilityRegistry(java.util.function.Supplier<List<AnalysisAbility>> contributed) {
        this.contributedSupplier = java.util.Objects.requireNonNull(contributed);
    }

    public AnalysisAbilityRegistry(List<AnalysisAbility> contributed) {
        this.contributedSupplier = () -> contributed;
    }

    private synchronized Map<String, AnalysisAbility> frozen() {
        if (abilities == null) {
            var map = new LinkedHashMap<String, AnalysisAbility>();
            for (var a : contributedSupplier.get()) {
                if (a == null || a.id() == null || a.id().isBlank()) {
                    throw new IllegalArgumentException("AnalysisAbility id is required");
                }
                var prev = map.putIfAbsent(a.id(), a);
                if (prev != null) {
                    throw new IllegalArgumentException("Duplicate analysis ability id: " + a.id());
                }
            }
            abilities = Map.copyOf(map);
        }
        return abilities;
    }

    public List<AnalysisAbility> all() { return List.copyOf(frozen().values()); }


    /**
     * 宽松查找（2026-11-17 修复：能力 id 统一为蛇形 {@code analyst_fundamentals}
     * 后，旧逻辑 {@code "analyst-" + s} 造出连字符形态永远查不到——quick 诊断的
     * ask_analyst 4 次全部秒失败）。
     *
     * <p>兼容四种输入：全 id（{@code analyst_fundamentals}）、历史连字符 id
     * （{@code analyst-fundamentals}）、裸角色名（{@code fundamentals} /
     * {@code technical}）、中文 title。
     */
    public AnalysisAbility findFlexible(String idOrRole) {
        if (idOrRole == null || idOrRole.isBlank()) return null;
        String s = idOrRole.strip().toLowerCase();
        Map<String, AnalysisAbility> f = frozen();
        // ① 全 id 直查（当前规范形态）
        var direct = f.get(s);
        if (direct != null) return direct;
        // ② 历史连字符形态（analyst-fundamentals）+ 裸名补前缀（fundamentals）
        String hy = s.replace('_', '-');
        String us = s.replace('-', '_');
        for (String cand : List.of(hy, us, "analyst_" + us, "analyst-" + hy,
                "analyst-" + us, "analyst_" + hy)) {
            var hit = f.get(cand);
            if (hit != null) return hit;
        }
        // ③ 中文 title
        for (var a : abilities.values())
            if (a.title().equals(idOrRole.strip())) return a;
        return null;
    }
}
