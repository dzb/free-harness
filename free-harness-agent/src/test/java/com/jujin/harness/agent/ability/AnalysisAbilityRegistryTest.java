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
    void findFlexibleAcceptsAllHistoricalForms() {
        // 真实能力 id 已是蛇形（2026-11-17 角色 id 统一）——覆盖四种输入形态。
        // 事故：findFlexible 旧逻辑 "analyst-" + s 造连字符形态，蛇形 id 永远查不到，
        // quick 诊断的 ask_analyst 4 次全部秒失败（模型诚实报告失败，但功能是坏的）。
        var r = new AnalysisAbilityRegistry(List.of(
            ability("analyst_technical", "技术面分析"),
            ability("analyst_fundamentals", "基本面分析")));
        assertEquals("analyst_fundamentals", r.findFlexible("analyst_fundamentals").id(),
            "① 全 id（规范形态）");
        assertEquals("analyst_fundamentals", r.findFlexible("fundamentals").id(), "② 裸角色名");
        assertEquals("analyst_fundamentals", r.findFlexible("analyst-fundamentals").id(),
            "③ 历史连字符 id");
        assertEquals("analyst_fundamentals", r.findFlexible("基本面分析").id(), "④ 中文标题");
        assertEquals("analyst_technical", r.findFlexible("technical").id());
        assertNull(r.findFlexible("ghost"));
        assertNull(r.findFlexible(null));
        assertNull(r.findFlexible("  "));
    }
}
