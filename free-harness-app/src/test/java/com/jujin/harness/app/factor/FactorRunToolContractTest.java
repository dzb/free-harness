package com.jujin.harness.app.factor;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E2 工具合同：factor_run/run_status/run_cancel/screen_factor 的治理元数据与参数。 */
class FactorRunToolContractTest {

    private final FactorRunAbility ability = new FactorRunAbility();

    private ToolDef tool(String name) {
        return ability.tools(Ability.Bindings.of(Map.of("userId", "local"))).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> params(ToolDef t) {
        Object props = t.inputSchemaMap().get("properties");
        assertTrue(props instanceof Map<?, ?>);
        return ((Map<?, ?>) props).keySet().stream().map(String::valueOf).toList();
    }

    @Test
    void exposesFourTools() {
        assertEquals("factor-run", ability.id());
        assertEquals(List.of("factor_run", "factor_run_status", "factor_run_cancel",
                "screen_factor"),
            ability.tools(Ability.Bindings.NONE).stream().map(ToolDef::name).toList());
    }

    @Test
    void factorRunIsWriteHeavyAndAlwaysAsk() {
        var t = tool("factor_run");
        assertFalse(t.readOnly());
        assertTrue(t.alwaysAsk(), "factor_run 必须逐次审批");
        assertEquals(ToolDef.ResourceClass.HEAVY, t.resourceClass());
        assertEquals(120_000L, t.timeoutMs());
        assertTrue(params(t).containsAll(List.of("factorRef", "start", "end")));
        Object required = t.inputSchemaMap().get("required");
        assertTrue(required instanceof List<?> req && req.contains("factorRef")
            && req.contains("start") && req.contains("end"), String.valueOf(required));
    }

    @Test
    void statusIsReadLightAndCancelIsAsk() {
        var status = tool("factor_run_status");
        assertTrue(status.readOnly());
        assertFalse(status.alwaysAsk());
        assertEquals(ToolDef.ResourceClass.LIGHT, status.resourceClass());
        assertEquals(5_000L, status.timeoutMs());
        assertEquals(List.of("runId"), params(status));

        var cancel = tool("factor_run_cancel");
        assertTrue(cancel.alwaysAsk());
        assertEquals(5_000L, cancel.timeoutMs());
        assertEquals(List.of("runId"), params(cancel));
    }

    @Test
    void screenFactorIsReadHeavy() {
        var t = tool("screen_factor");
        assertTrue(t.readOnly());
        assertFalse(t.alwaysAsk());
        assertEquals(ToolDef.ResourceClass.HEAVY, t.resourceClass());
        assertEquals(120_000L, t.timeoutMs());
        assertTrue(params(t).containsAll(List.of("profileId", "date")));
    }
}
