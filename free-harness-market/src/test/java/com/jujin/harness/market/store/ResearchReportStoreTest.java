package com.jujin.harness.market.store;

import com.jujin.harness.market.client.EastmoneyResearchReportClient.Report;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 研报元数据存储：幂等覆盖、代码/日期/机构过滤、缓存时间。 */
class ResearchReportStoreTest {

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
    void upsertIsIdempotentAndFilters() {
        var r1 = report("A1", "600519", "中信证券", LocalDate.of(2026, 8, 20), "买入");
        var r2 = report("A2", "600519", "华泰证券", LocalDate.of(2026, 9, 10), "增持");
        store.upsertAll(List.of(r1, r2));
        store.upsertAll(List.of(r1));   // 重复采集不新增

        var all = store.query("600519", LocalDate.of(2026, 1, 1), null, 10);
        assertEquals(2, all.size(), "按 info_code 去重");
        assertEquals("A2", all.get(0).infoCode(), "日期倒序");

        var citic = store.query("600519", LocalDate.of(2026, 1, 1), "中信", 10);
        assertEquals(1, citic.size());
        assertEquals("中信证券", citic.get(0).org());

        assertTrue(store.latestFetched("600519").isEmpty(), "仅入库不代表抓取完成");
        store.markFetched("600519");
        assertTrue(store.latestFetched("600519").isPresent());
        assertTrue(store.latestFetched("000001").isEmpty());
    }

    private static Report report(String id, String code, String org, LocalDate date, String rating) {
        return new Report(id, code, "研报" + id, org, "张三", rating, null, date, "白酒",
            12.0, 20.0, 14.0, 18.0, "https://pdf.dfcfw.com/pdf/H3_" + id + "_1.pdf",
            "eastmoney-report");
    }
}
