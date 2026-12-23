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

    private static String oldHome;
    private static String oldDataDir;
    private static MemoryStore store;
    private static MemoryAbility ability;
    private static com.jujin.freeway.db.Database db;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        oldHome = System.getProperty("harness.home");
        oldDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.home", dir.toString());
        // memoryDir 在 DATA_DIR 下（<DATA_DIR>/memory）
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        db = TestDbs.tempSqlite(dir);
        store = new MemoryStore(db);
        ability = new MemoryAbility(store);
        store.write("default", "user", "pref_look", "习惯", "先看资金面再看技术面", 6, null);
        store.write("default", "stock", "stock_600519", "茅台", "白酒龙头提价预期", 6, null);
    }

    @AfterAll
    static void tearDown() {
        // Windows 上必须显式关连接：@TempDir 删除时 SQLite 句柄未释放会 EBUSY
        if (db != null) db.close();
        if (oldHome != null) System.setProperty("harness.home", oldHome);
        else System.clearProperty("harness.home");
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
    void memoryWriteRequiresApprovalButSearchDoesNot() {
        assertTrue(ability.autoAllow("memory_search", true), "只读检索免审批");
        assertFalse(ability.autoAllow("memory_write", false),
            "写入会注入后续 system prompt，必须走审批");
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
