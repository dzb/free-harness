package com.jujin.harness.infra.memory;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 记忆工具面：search 合并了「按类型列表」视图。 */
class MemoryAbilityTest {

    private static String oldDataDir;
    private static MemoryStore store;
    private static MemoryAbility ability;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        oldDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.data.dir", dir.toString());
        store = new MemoryStore(TestDbs.tempSqlite(dir));
        ability = new MemoryAbility(store);
        store.write("default", "user", "pref_look", "习惯", "先看资金面再看技术面", 6, null);
        store.write("default", "stock", "stock_600519", "茅台", "白酒龙头提价预期", 6, null);
    }

    @AfterAll
    static void tearDown() {
        if (oldDataDir != null) System.setProperty("harness.data.dir", oldDataDir);
        else System.clearProperty("harness.data.dir");
    }

    private static ToolDef tool(String name) {
        return ability.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void toolsCollapseListIntoSearcher() {
        var names = ability.tools(Ability.Bindings.NONE).stream().map(ToolDef::name).toList();
        assertEquals(List.of("memory_search", "memory_write"), names);
    }

    @Test
    void listModeWhenQueryOmitted() throws Exception {
        String out = tool("memory_search").execute(JsonUtils.parseObject("{\"type\":\"user\"}"));
        assertTrue(out.contains("pref_look"), out);
        assertFalse(out.contains("stock_600519"), "按类型列表不应串类型: " + out);
    }

    @Test
    void searchModeWhenQueryGiven() throws Exception {
        String out = tool("memory_search").execute(
            JsonUtils.parseObject("{\"query\":\"资金面\"}"));
        assertTrue(out.contains("pref_look"), out);
    }
}
