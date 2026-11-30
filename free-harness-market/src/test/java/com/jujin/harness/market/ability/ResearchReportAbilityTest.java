package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.client.EastmoneyResearchReportClient.Report;
import com.jujin.harness.market.store.ResearchReportStore;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 研报工具：元数据输出、PDF 链接、24h 缓存、失败回退。 */
class ResearchReportAbilityTest {

    private com.jujin.freeway.db.Database db;
    private ResearchReportStore store;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        db = TestDbs.tempSqlite(dir);
        store = new ResearchReportStore(db);
    }

    @AfterEach
    void tearDown() { db.close(); }

    @Test
    void returnsMetadataAndCachesForADay() throws Exception {
        var calls = new AtomicInteger();
        var a = ResearchReportAbility.withSource(store, (code, from, to, max) -> {
            calls.incrementAndGet();
            return List.of(report());
        });
        var tool = a.tools(Ability.Bindings.NONE).get(0);
        assertEquals("search_research_reports", tool.name());
        assertTrue(tool.readOnly());

        var m = JsonUtils.parseObject(tool.execute(
            JsonUtils.parseObject("{\"code\":\"600519\",\"days\":90}")));
        assertEquals(1, m.getInt("count").intValue());
        assertTrue(m.getBoolean("refreshed"));
        var row = m.getArray("reports").getObject(0);
        assertEquals("中信证券", row.getString("org"));
        assertEquals("买入", row.getString("rating"));
        assertTrue(row.getString("pdf").contains("H3_A1_1.pdf"));

        // 24h 内第二次查询不再打源
        tool.execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertEquals(1, calls.get(), "同代码 24h 内应命中本地缓存");
    }

    @Test
    void fetchFailureFallsBackToLocalCache() throws Exception {
        store.upsertAll(List.of(report()));
        var a = ResearchReportAbility.withSource(store, (code, from, to, max) -> {
            throw new IllegalStateException("eastmoney down");
        });
        // 让缓存"过期"，强制尝试刷新
        db.execute("UPDATE research_reports SET fetched_at = ? WHERE code = ?",
            java.time.Instant.now().minusSeconds(86400 * 2).toString(), "600519");
        var m = JsonUtils.parseObject(a.tools(Ability.Bindings.NONE).get(0).execute(
            JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(1, m.getInt("count").intValue(), "失败时回退本地缓存");
        assertTrue(String.valueOf(m.get("degraded")).contains("eastmoney down"));
    }

    private static Report report() {
        return new Report("A1", "600519", "白酒龙头提价", "中信证券", "张三", "买入", null,
            LocalDate.now().minusDays(5), "白酒", 12.0, 20.0, 14.0, 18.0,
            "https://pdf.dfcfw.com/pdf/H3_A1_1.pdf", "eastmoney-report");
    }
}
