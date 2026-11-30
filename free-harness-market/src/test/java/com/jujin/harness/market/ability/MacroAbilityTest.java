package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.client.EastmoneyMacroClient.Point;
import com.jujin.harness.market.store.MacroStore;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 宏观工具：序列查询、24h 缓存、全量最新、失败回退。 */
class MacroAbilityTest {

    private com.jujin.freeway.db.Database db;
    private MacroStore store;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        db = TestDbs.tempSqlite(dir);
        store = new MacroStore(db);
    }

    @AfterEach
    void tearDown() { db.close(); }

    private static Point point(String series) {
        return new Point(series, "2026-10", 1.5, 1.5, 0.1, "%", "test");
    }

    @Test
    void selectedSeriesReturnsHistoryAndCaches() throws Exception {
        var calls = new AtomicInteger();
        var a = MacroAbility.withSource(store, (series, limit) -> {
            calls.incrementAndGet();
            return List.of(point(series));
        });
        var tool = a.tools(Ability.Bindings.NONE).get(0);
        assertEquals("get_macro", tool.name());
        assertTrue(tool.readOnly());

        var m = JsonUtils.parseObject(tool.execute(
            JsonUtils.parseObject("{\"series\":\"cpi\",\"periods\":3}")));
        assertEquals(1, m.getArray("series").size());
        assertEquals(1, m.getArray("series").getObject(0).getArray("points").size());
        assertNull(m.get("degraded"));

        tool.execute(JsonUtils.parseObject("{\"series\":\"cpi\"}"));
        assertEquals(1, calls.get(), "同序列 24h 内命中缓存");
    }

    @Test
    void noSeriesReturnsLatestForAll() throws Exception {
        var calls = new AtomicInteger();
        var a = MacroAbility.withSource(store, (series, limit) -> {
            calls.incrementAndGet();
            return List.of(point(series));
        });
        var m = JsonUtils.parseObject(a.tools(Ability.Bindings.NONE).get(0)
            .execute(JsonUtils.parseObject("{}")));
        assertEquals(6, m.getArray("series").size());
        assertEquals(6, calls.get());
        for (int i = 0; i < 6; i++) {
            assertEquals(1, m.getArray("series").getObject(i).getArray("points").size(),
                "省略 series 只返回最新一期");
        }
    }

    @Test
    void failureFallsBackToLocalWithDegraded() throws Exception {
        store.upsertAll(List.of(point("cpi")));
        var a = MacroAbility.withSource(store, (series, limit) -> {
            throw new IllegalStateException("eastmoney down");
        });
        var m = JsonUtils.parseObject(a.tools(Ability.Bindings.NONE).get(0)
            .execute(JsonUtils.parseObject("{\"series\":\"cpi\"}")));
        assertEquals(1, m.getArray("series").getObject(0).getArray("points").size());
        assertTrue(String.valueOf(m.get("degraded")).contains("eastmoney down"));
    }

    @Test
    void unknownSeriesRejected() throws Exception {
        var a = MacroAbility.withSource(store, (series, limit) -> List.of(point(series)));
        String out = a.tools(Ability.Bindings.NONE).get(0).execute(
            JsonUtils.parseObject("{\"series\":\"cpi_bad\"}"));
        assertTrue(out.contains("未知宏观序列"), out);
    }
}
