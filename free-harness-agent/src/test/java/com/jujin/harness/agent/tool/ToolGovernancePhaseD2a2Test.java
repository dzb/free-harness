package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2a-2 补充契约（ToolRuntimeTest 之外）：
 * LIGHT 旧矩阵 characterization、HEAVY readOnly 必须 ASK（用户显式 ALLOW 例外）、
 * TRADE 不可被 AUTO/ALLOW/记忆绕过、READONLY DENY、ownerless/未知工具。
 */
class ToolGovernancePhaseD2a2Test {

    /** owner 默认 autoAllow=readOnly；allowWrites=true 时写工具也自动放行。 */
    private record TestAbility(String id, boolean allowWrites) implements Ability {
        @Override public String title() { return id; }
        @Override public String whenToUse() { return "when"; }
        @Override public List<ToolDef> tools(Bindings run) { return List.of(); }
        @Override public boolean autoAllow(String toolName, boolean readOnly) {
            return allowWrites || readOnly;
        }
    }

    private static final Ability OWNER = new TestAbility("owner", false);
    private static final Ability WRITE_ALLOW = new TestAbility("write-allow", true);

    private static ToolFace face(Ability owner, ToolDef... tools) {
        var owners = new LinkedHashMap<String, Ability>();
        for (var t : tools) owners.put(t.name(), owner);
        return new ToolFace(AgentSpec.of("ag", "Agent", List.of()),
            List.of(tools), List.of(owner), Map.copyOf(owners));
    }

    private static ToolFace ownerless(ToolDef... tools) {
        return new ToolFace(AgentSpec.of("ag", "Agent", List.of()),
            List.of(tools), List.of(), Map.of());
    }

    private static ToolDef tool(String name, BuilderCustomizer c) {
        var b = ToolDef.builder(name).description("d");
        c.apply(b);
        return b.executor(args -> "ran:" + name).build();
    }

    @FunctionalInterface
    private interface BuilderCustomizer { void apply(ToolDef.Builder b); }

    private static ToolDef lightRead() {
        return tool("light_read", ToolDef.Builder::readOnly);
    }

    private static ToolDef lightWrite() {
        return tool("light_write", b -> { });
    }

    private static ToolDef heavyRead() {
        return tool("heavy_read", b -> { b.readOnly(); b.heavy(); });
    }

    private static ToolDef heavyWrite() {
        return tool("heavy_write", ToolDef.Builder::heavy);
    }

    private static ToolDef trade() {
        return tool("trade_tool", ToolDef.Builder::trade);
    }

    private static ToolRuntime runtime(PermissionEngine.Rule... rules) {
        return new ToolRuntime(new PermissionEngine(List.of(rules),
            PermissionEngine.Decision.ALLOW));
    }

    private static ApprovalScope scope(ApprovalMode mode) {
        return new ApprovalScope(mode);
    }

    private static PermissionEngine.Decision decide(ToolRuntime rt, ToolFace f, String name,
                                                     ApprovalScope s) {
        return rt.preflight(f, name, JsonUtils.parseObject("{\"x\":\"1\"}"), s).decision();
    }

    @Test
    void lightReadOnlyCharacterization() {
        var rt = runtime();
        var f = face(OWNER, lightRead());
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(rt, f, "light_read", scope(ApprovalMode.ASK)));
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(rt, f, "light_read", scope(ApprovalMode.AUTO)));
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(rt, f, "light_read", scope(ApprovalMode.READONLY)));

        var ownerless = ownerless(lightRead());
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, ownerless, "light_read", scope(ApprovalMode.ASK)),
            "ownerless 只读仍 fail-closed");
    }

    @Test
    void lightWriteCharacterization() {
        var rt = runtime();
        var f = face(OWNER, lightWrite());
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, f, "light_write", scope(ApprovalMode.ASK)));
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(rt, f, "light_write", scope(ApprovalMode.AUTO)));
        assertEquals(PermissionEngine.Decision.DENY,
            decide(rt, f, "light_write", scope(ApprovalMode.READONLY)));

        var ownerless = ownerless(lightWrite());
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, ownerless, "light_write", scope(ApprovalMode.AUTO)),
            "AUTO + 无 owner 仍不得自动放行");

        var writeAllow = face(WRITE_ALLOW, lightWrite());
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(rt, writeAllow, "light_write", scope(ApprovalMode.ASK)),
            "owner.autoAllow 覆写仍生效");
    }

    @Test
    void alwaysAskAndRememberedCharacterization() {
        var ask = runtime();
        var f = face(OWNER, lightWrite());
        var s = scope(ApprovalMode.ASK);
        s.remember("light_write", Map.of("x", "1"));
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(ask, f, "light_write", s), "remembered 同参数放行");
        assertEquals(PermissionEngine.Decision.ASK,
            ask.preflight(f, "light_write", JsonUtils.parseObject("{\"x\":\"2\"}"), s).decision(),
            "不同参数不得命中记忆");

        var hard = face(OWNER, tool("hard_write", b -> b.alwaysAsk()));
        s.remember("hard_write", Map.of("x", "1"));
        assertEquals(PermissionEngine.Decision.ASK,
            decide(ask, hard, "hard_write", s), "alwaysAsk 不受记忆影响");
        assertEquals(PermissionEngine.Decision.ASK,
            decide(ask, hard, "hard_write", scope(ApprovalMode.AUTO)));

        var allowRule = runtime(PermissionEngine.Rule.of("allow-hard", "hard_write",
            PermissionEngine.Decision.ALLOW, 10, "用户放行"));
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(allowRule, hard, "hard_write", scope(ApprovalMode.ASK)),
            "用户显式 ALLOW 仍可放行 alwaysAsk（现状契约）");
    }

    @Test
    void heavyReadOnlyAlwaysAsksExceptExplicitUserAllow() {
        var rt = runtime();
        var f = face(WRITE_ALLOW, heavyRead());   // 连写工具都 autoAllow 的 owner
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, f, "heavy_read", scope(ApprovalMode.ASK)),
            "HEAVY readOnly 必须 ASK，owner.autoAllow 不得放行");
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, f, "heavy_read", scope(ApprovalMode.AUTO)),
            "AUTO 不得放行 HEAVY readOnly");

        var allowRule = runtime(PermissionEngine.Rule.of("allow-heavy", "heavy_read",
            PermissionEngine.Decision.ALLOW, 10, "用户放行"));
        assertEquals(PermissionEngine.Decision.ALLOW,
            decide(allowRule, f, "heavy_read", scope(ApprovalMode.ASK)),
            "用户显式 ALLOW 可放行 HEAVY");

        var denyRule = runtime(PermissionEngine.Rule.of("deny-heavy", "heavy_read",
            PermissionEngine.Decision.DENY, 10, "禁用"));
        assertEquals(PermissionEngine.Decision.DENY,
            decide(denyRule, f, "heavy_read", scope(ApprovalMode.AUTO)));

        // 非只读 HEAVY：AUTO 也不得自动放行
        var hw = face(OWNER, heavyWrite());
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, hw, "heavy_write", scope(ApprovalMode.AUTO)));
    }

    @Test
    void tradeCannotBeBypassed() {
        var rt = runtime();
        var f = face(WRITE_ALLOW, trade());
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, f, "trade_tool", scope(ApprovalMode.ASK)));
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, f, "trade_tool", scope(ApprovalMode.AUTO)),
            "AUTO 不得放行 TRADE");

        var s = scope(ApprovalMode.ASK);
        s.remember("trade_tool", Map.of("x", "1"));
        assertEquals(PermissionEngine.Decision.ASK,
            decide(rt, f, "trade_tool", s), "remembered 不得放行 TRADE");

        var allowRule = runtime(PermissionEngine.Rule.of("allow-trade", "trade_tool",
            PermissionEngine.Decision.ALLOW, 10, "用户放行"));
        assertEquals(PermissionEngine.Decision.ASK,
            decide(allowRule, f, "trade_tool", scope(ApprovalMode.ASK)),
            "用户显式 ALLOW 也不能绕过 TRADE");

        assertEquals(PermissionEngine.Decision.DENY,
            decide(rt, f, "trade_tool", scope(ApprovalMode.READONLY)),
            "READONLY 必须拒绝交易");
        var pf = rt.preflight(f, "trade_tool", JsonUtils.parseObject("{}"),
            scope(ApprovalMode.ASK));
        assertTrue(pf.reason().contains("交易"), pf.reason());
    }

    @Test
    void unknownToolAllowsPreflightForDispatchError() {
        var rt = runtime();
        var f = face(OWNER, lightRead());
        var pf = rt.preflight(f, "not_registered", JsonUtils.parseObject("{}"),
            scope(ApprovalMode.ASK));
        assertEquals(PermissionEngine.Decision.ALLOW, pf.decision());
        assertNull(pf.def());
    }
}
