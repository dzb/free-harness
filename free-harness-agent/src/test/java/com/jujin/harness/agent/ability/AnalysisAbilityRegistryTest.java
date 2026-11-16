package com.jujin.harness.agent.ability;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;


/** 分析能力池 — 同构纪律（去重/fail-fast）+ 宽松查找。 */
class AnalysisAbilityRegistryTest {

    private static AnalysisAbility ability(String id, String title) {
        return new AnalysisAbility() {
            @Override public String id() { return id; }
            @Override public String title() { return title; }
            @Override public String whenToUse() { return "W"; }
            @Override public String analyze(String question, String priorReport,
                                             Ability.Bindings run) { return "a"; }
        };
    }

    @Test
    void duplicateIdRejected() {
        // 惰性契约：校验延迟到首次 all()
        var r = new AnalysisAbilityRegistry(List.of(ability("a", "A"), ability("a", "A2")));
        assertThrows(IllegalArgumentException.class, r::all);
    }

    @Test
    void lookupByIdViaAll() {
        // require() 已删（0 生产调用）——按 id 取能力走 all() 流过滤
        var r = new AnalysisAbilityRegistry(List.of(ability("analyst-market", "技术面分析")));
        assertEquals(1, r.all().size());
        assertTrue(r.all().stream().anyMatch(a -> "analyst-market".equals(a.id())));
    }

    @Test
    void findFlexibleAcceptsRoleAndLabelForms() {
        var r = new AnalysisAbilityRegistry(List.of(
            ability("analyst-market", "技术面分析"),
            ability("analyst-fundamentals", "基本面分析")));
        assertEquals("analyst-fundamentals", r.findFlexible("fundamentals").id(),
            "裸角色名");
        assertEquals("analyst-market", r.findFlexible("analyst-market").id(), "全 id");
        assertEquals("analyst-fundamentals", r.findFlexible("基本面分析").id(), "中文标题");
        assertNull(r.findFlexible("ghost"));
        assertNull(r.findFlexible(null));
        assertNull(r.findFlexible("  "));
    }
}
