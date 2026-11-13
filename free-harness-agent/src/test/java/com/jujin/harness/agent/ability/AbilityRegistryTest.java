package com.jujin.harness.agent.ability;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;


/** 能力池单测 — 注册去重、AgentSpec 解析、视野收窄、先注册者胜、未知能力 fail-fast。 */
class AbilityRegistryTest {

    private static ToolDef tool(String name) {
        return ToolDef.builder(name).description("d-" + name)
            .executor(args -> name)
            .build();
    }

    private static Ability ability(String id, ToolDef... tools) {
        return new Ability() {
            @Override public String id() { return id; }
            @Override public String title() { return "T-" + id; }
            @Override public String whenToUse() { return "W-" + id; }
            @Override public List<ToolDef> tools(Bindings run) { return List.of(tools); }
        };
    }

    @Test
    void duplicateAbilityIdRejected() {
        // 惰性契约：校验延迟到首次 all()/require()（构造不炸，使用炸）
        var r = new AbilityRegistry(List.of(ability("a", tool("t1")), ability("a", tool("t2"))));
        assertThrows(IllegalArgumentException.class, r::all);
    }

    @Test
    void blankIdRejected() {
        var r = new AbilityRegistry(List.of(ability(" ", tool("t1"))));
        assertThrows(IllegalArgumentException.class, r::all);
    }

    @Test
    void resolveSelectsFromAbilities() {
        var registry = new AbilityRegistry(List.of(
            ability("a", tool("t_a1"), tool("t_a2")),
            ability("b", tool("t_b1"))));
        var spec = AgentSpec.of("ag", "Agent", List.of("a", "b"));
        var face = registry.resolve(spec, Ability.Bindings.NONE);

        assertEquals(3, face.tools().size());
        assertEquals(List.of("t_a1", "t_a2", "t_b1"),
            face.tools().stream().map(ToolDef::name).toList());
        assertEquals(2, face.sources().size());
        assertNotNull(face.tool("t_b1"));
        assertNull(face.tool("nope"));
    }

    @Test
    void unknownAbilityIdFailsFast() {
        var registry = new AbilityRegistry(List.of(ability("a", tool("t1"))));
        var spec = AgentSpec.of("ag", "Agent", List.of("a", "ghost"));
        // AgentSpec 写错 id 是装配错误 — fail-fast 优于静默缩视野
        assertThrows(IllegalArgumentException.class,
            () -> registry.resolve(spec, Ability.Bindings.NONE));
    }

    @Test
    void deniedToolsNarrowTheFace() {
        var registry = new AbilityRegistry(List.of(ability("a", tool("t1"), tool("t2"))));
        var spec = new AgentSpec("ag", "Agent", List.of("a"),
            java.util.Set.of("t2"), "", "");
        var face = registry.resolve(spec, Ability.Bindings.NONE);
        assertEquals(List.of("t1"), face.tools().stream().map(ToolDef::name).toList());
    }

    @Test
    void duplicateToolNameFirstWins() {
        // cindy 决策：同名先注册者胜（防冒名顶替）
        var registry = new AbilityRegistry(List.of(
            ability("first", tool("same")),
            ability("second", tool("same"))));
        var face = registry.resolve(
            AgentSpec.of("ag", "Agent", List.of("first", "second")), Ability.Bindings.NONE);
        assertEquals(1, face.tools().size());
        assertEquals("d-same", face.tools().get(0).description());
    }

    @Test
    void bindingsFlowToTools() {
        Ability dynamic = new Ability() {
            @Override public String id() { return "dyn"; }
            @Override public String title() { return "T"; }
            @Override public String whenToUse() { return "W"; }
            @Override public List<ToolDef> tools(Bindings run) {
                // 模拟 MarketDataAbility：无 code 绑定时不露 getFundFlow
                if (!run.has("code")) return List.of(tool("search_news"));
                return List.of(tool("search_news"), tool("get_fund_flow"));
            }
        };
        var registry = new AbilityRegistry(List.of(dynamic));
        var spec = AgentSpec.of("ag", "Agent", List.of("dyn"));

        assertEquals(1, registry.resolve(spec, Ability.Bindings.NONE).tools().size());
        var withCode = registry.resolve(spec, Ability.Bindings.of(Map.of("code", "600519")));
        assertEquals(2, withCode.tools().size());
    }

    @Test
    void emptySpecGivesEmptyFace() {
        var registry = new AbilityRegistry(List.of(ability("a", tool("t1"))));
        var face = registry.resolve(AgentSpec.of("ag", "Agent", List.of()), Ability.Bindings.NONE);
        assertTrue(face.tools().isEmpty());
        assertTrue(face.sources().isEmpty());
    }
}
