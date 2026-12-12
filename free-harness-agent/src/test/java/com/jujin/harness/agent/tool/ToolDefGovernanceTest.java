package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D2a 工具治理元数据：默认/覆盖/非法组合/负值/degraded/fromRawSchema/原语义回归。 */
class ToolDefGovernanceTest {

    private static ToolDef.Builder base(String name) {
        return ToolDef.builder(name).description("d")
            .executor(args -> "ok");
    }

    @Test
    void readOnlyDefaultsToReadLight() {
        var t = base("read_tool").readOnly().build();
        assertEquals(ToolDef.ResourceClass.LIGHT, t.resourceClass());
        assertEquals(ToolDef.SideEffect.READ, t.sideEffect());
        assertEquals(0, t.maxConcurrent());
        assertEquals(0, t.maxOutputChars());
        assertTrue(t.readOnly());
    }

    @Test
    void writeDefaultsToWriteLight() {
        var t = base("write_tool").build();
        assertEquals(ToolDef.ResourceClass.LIGHT, t.resourceClass());
        assertEquals(ToolDef.SideEffect.WRITE, t.sideEffect());
    }

    @Test
    void explicitClassesAndLimits() {
        var heavy = base("heavy_tool").heavy().maxConcurrent(2).maxOutputChars(4000).build();
        assertEquals(ToolDef.ResourceClass.HEAVY, heavy.resourceClass());
        assertEquals(2, heavy.maxConcurrent());
        assertEquals(4000, heavy.maxOutputChars());

        assertEquals(ToolDef.ResourceClass.NETWORK, base("net").network().readOnly().build()
            .resourceClass());
        assertEquals(ToolDef.ResourceClass.FINANCIAL, base("fin").financial().build()
            .resourceClass());
        assertEquals(1, base("heavy_default").heavy().build().maxConcurrent(),
            "HEAVY 未声明并发时默认 1");
        assertEquals(0, base("light_default").build().maxConcurrent(), "非 HEAVY 默认不限");
        assertEquals(ToolDef.ResourceClass.HEAVY, base("explicit").resource(
            ToolDef.ResourceClass.HEAVY).build().resourceClass());
        assertEquals(ToolDef.SideEffect.WRITE, base("explicit2").sideEffect(
            ToolDef.SideEffect.WRITE).build().sideEffect());
    }

    @Test
    void tradeForcesAlwaysAsk() {
        var t = base("trade_tool").trade().build();
        assertEquals(ToolDef.SideEffect.TRADE, t.sideEffect());
        assertTrue(t.alwaysAsk(), "trade() 自动加硬审批闸");
    }

    @Test
    void illegalCombinationsThrow() {
        assertThrows(IllegalArgumentException.class,
            () -> base("a").readOnly().sideEffect(ToolDef.SideEffect.WRITE).build());
        assertThrows(IllegalArgumentException.class,
            () -> base("b").sideEffect(ToolDef.SideEffect.READ).build());
        assertThrows(IllegalArgumentException.class,
            () -> base("c").sideEffect(ToolDef.SideEffect.TRADE).build(), "TRADE 缺 alwaysAsk");
        assertThrows(IllegalArgumentException.class,
            () -> base("d").maxConcurrent(-1).build());
        assertThrows(IllegalArgumentException.class,
            () -> base("e").maxOutputChars(-1).build());
    }

    @Test
    void degradedKeepsGovernance() {
        var original = base("mcp_tool").heavy().maxConcurrent(1).maxOutputChars(500).build();
        var degraded = original.degraded("short", "{\"type\":\"object\"}");

        assertEquals("short", degraded.description());
        assertEquals(ToolDef.ResourceClass.HEAVY, degraded.resourceClass());
        assertEquals(ToolDef.SideEffect.WRITE, degraded.sideEffect());
        assertEquals(1, degraded.maxConcurrent());
        assertEquals(500, degraded.maxOutputChars());
        assertEquals(original.readOnly(), degraded.readOnly());
        assertEquals(original.alwaysAsk(), degraded.alwaysAsk());
        assertEquals(original.timeoutMs(), degraded.timeoutMs());
    }

    @Test
    void fromRawSchemaDefaultsByReadOnly() {
        var ro = ToolDef.fromRawSchema("mcp_read", "d", "{\"type\":\"object\"}", true,
            args -> "ok");
        assertEquals(ToolDef.ResourceClass.LIGHT, ro.resourceClass());
        assertEquals(ToolDef.SideEffect.READ, ro.sideEffect());

        var rw = ToolDef.fromRawSchema("mcp_write", "d", null, false, args -> "ok");
        assertEquals(ToolDef.ResourceClass.HEAVY, rw.resourceClass());
        assertEquals(ToolDef.SideEffect.WRITE, rw.sideEffect());
        assertEquals("{\"type\":\"object\"}", rw.inputSchema());
    }

    @Test
    void originalSemanticsUnchanged() throws Exception {
        var t = ToolDef.builder("legacy_tool").description("d")
            .param("x", "值")
            .readOnly()
            .timeoutMs(1234)
            .executor(args -> "done")
            .build();
        assertTrue(t.readOnly());
        assertTrue(!t.alwaysAsk());
        assertEquals(1234, t.timeoutMs());
        assertEquals("done", t.execute(JsonUtils.parseObject("{\"x\":\"1\"}")));
    }
}
