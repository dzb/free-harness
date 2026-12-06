package com.jujin.harness.diagnosis.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 诊断 FTS 派生索引 — CJK 双路搜索、count 校验触发重建、索引失败不影响真源。 */
class DiagnosisSearchIndexTest {

    private static Database db;
    private static Path dir;
    private static JsonlDiagnosisStore store;
    private static DiagnosisSearchIndex index;

    @BeforeAll
    static void setUp(@TempDir Path d) {
        dir = d;
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + d.resolve("t.db") + "?busy_timeout=10000", "sa", ""));
        index = new DiagnosisSearchIndex(db, d.resolve("store/diagnosis"));
        store = new JsonlDiagnosisStore(d.resolve("store/diagnosis"), index);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    private static Map<String, Object> result(String code, String name, String date,
                                              String decision, String reasoning) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("name", name);
        m.put("date", date);
        m.put("decision", decision);
        m.put("reasoning", reasoning);
        m.put("keyFactor", "");
        m.put("invalidation", "");
        return m;
    }

    private static void save(String code, String name, String date, String decision,
                             String reasoning) throws Exception {
        saveStyle(code, name, date, decision, reasoning, "value");
    }

    private static void saveStyle(String code, String name, String date, String decision,
                                  String reasoning, String style) throws Exception {
        saveStyleFp(code, name, date, decision, reasoning, style, null);
    }

    private static void saveStyleFp(String code, String name, String date, String decision,
                                    String reasoning, String style, String fingerprint) throws Exception {
        var r = new com.jujin.harness.diagnosis.DiagnosisResult(
            code, name, date,
            com.jujin.harness.diagnosis.DiagnosisResult.Decision.valueOf(decision),
            new java.math.BigDecimal("70"), reasoning,
            List.of(), "", "", "", "",
            new java.math.BigDecimal("15"), null, "", "", "", "",
            List.of(), false);
        store.save(r, com.jujin.harness.market.Market.CN, style, fingerprint);
    }

    @Test
    void cjkSubstringSearchViaLikeFallback() throws Exception {
        save("600519", "贵州茅台", "2026-11-05", "HOLD",
            "白酒行业深度调整，批价从1840跌至1600一线，安全边际不足不加仓。");
        save("000858", "五粮液", "2026-11-04", "BUY",
            "动销回暖叠加提价，估值修复可期。");

        // 中文子串：unicode61 MATCH 做不到，LIKE 兜底必须命中
        List<Map<String, Object>> hits = index.search("批价", 10);
        assertFalse(hits.isEmpty(), "中文子串搜索应命中（LIKE 兜底）");
        assertEquals("600519", hits.get(0).get("code"));
        assertTrue(hits.get(0).get("excerpt").toString().contains("批价"));

        // 股票名搜索
        var byName = index.search("五粮液", 10);
        assertEquals("000858", byName.get(0).get("code"));
    }

    @Test
    void sameDayOppositeStylesAreDistinctRevisions() throws Exception {
        saveStyle("600000", "浦发银行", "2026-12-01", "BUY",
            "CASHFLOW 改善，估值修复。", "value");
        saveStyle("600000", "浦发银行", "2026-12-01", "SELL",
            "CASHFLOW 转弱，动量破位。", "momentum");

        var hits = index.search("CASHFLOW", 10).stream()
            .filter(h -> "600000".equals(h.get("code")))
            .toList();
        assertEquals(2, hits.size(), "同日同股的相反风格应保留两个修订");
        assertEquals(2, hits.stream().map(h -> h.get("revision")).distinct().count());
        assertTrue(hits.stream().allMatch(h -> ((Number) h.get("revisionCount")).intValue() == 2));
        assertEquals(2, ((java.util.List<?>) hits.get(0).get("relatedRevisions")).size());
        assertTrue(hits.stream().anyMatch(h -> "BUY".equals(h.get("decision"))));
        assertTrue(hits.stream().anyMatch(h -> "SELL".equals(h.get("decision"))));
    }

    @Test
    void matchLimitDoesNotTruncateBeforeRevisionDedup() throws Exception {
        // 两行同股同日不同修订，关键词只出现在 style 字段（MATCH 命中、LIKE 不命中）
        saveStyleFp("600001", "浦发银行", "2026-12-02", "BUY", "流水正文。", "value", "fp-a");
        saveStyleFp("600001", "浦发银行", "2026-12-02", "SELL", "流水正文。", "value", "fp-b");
        var hits = index.search("value", 2).stream()
            .filter(h -> "600001".equals(h.get("code")))
            .toList();
        assertEquals(2, hits.size(), "LIMIT 必须在 revision 合并之后生效");
        assertEquals(2, hits.stream().map(h -> h.get("revision")).distinct().count());
        assertTrue(hits.stream().allMatch(h -> ((Number) h.get("revisionCount")).intValue() == 2));
        assertEquals(2, ((java.util.List<?>) hits.get(0).get("relatedRevisions")).size());
    }

    @Test
    void asciiSearchViaMatch() throws Exception {
        save("601318", "中国平安", "2026-11-03", "HOLD",
            "NBV growth positive, embedded value stable at EV 89.5 per share.");
        var hits = index.search("embedded", 10);
        assertFalse(hits.isEmpty());
        assertEquals("601318", hits.get(0).get("code"));
    }

    @Test
    void rebuildTriggeredOnCountMismatch() throws Exception {
        save("600036", "招商银行", "2026-11-02", "HOLD", "NIM 企稳，零售不良率可控。");
        assertNotNull(index.search("零售不良", 5));

        // 模拟索引损坏/丢失（清空 FTS + meta）→ 新实例（等价重启）首搜触发重建
        db.execute("DELETE FROM diagnosis_fts");
        db.execute("DELETE FROM diagnosis_fts_meta");

        var reopened = new DiagnosisSearchIndex(db, dir.resolve("store/diagnosis"));
        var hits = reopened.search("零售不良", 5);
        assertFalse(hits.isEmpty(), "count 校验应触发全量重建并命中");
        assertEquals("600036", hits.get(0).get("code"));
    }

    @Test
    void fileIsSourceOfTruth() throws Exception {
        // 真源在 JSONL 文件——索引层全删后搜索仍能自愈
        save("000333", "美的集团", "2026-11-01", "BUY", "空调外销订单回暖，出口占比提升。");
        assertTrue(Files.exists(dir.resolve("store/diagnosis/history/CN_000333.jsonl")),
            "JSONL 真源必须存在");
        db.execute("DELETE FROM diagnosis_fts");
        db.execute("DELETE FROM diagnosis_fts_meta");
        // 新实例（等价重启）——文件为真源，搜索自愈
        var reopened = new DiagnosisSearchIndex(db, dir.resolve("store/diagnosis"));
        assertFalse(reopened.search("空调外销", 5).isEmpty());
    }

    @Test
    void emptyQueryReturnsEmpty() {
        assertTrue(index.search("", 10).isEmpty());
        assertTrue(index.search("  ", 10).isEmpty());
        assertTrue(index.search(null, 10).isEmpty());
    }

    @Test
    void ftsSyntaxInjectionFallsBackToLike() {
        // FTS 语法注入（引号/操作符）不得炸掉搜索
        var hits = index.search("\"AND\" OR)", 5);
        assertNotNull(hits);
    }
}
