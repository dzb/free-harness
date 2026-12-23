package com.jujin.harness.diagnosis.store;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * JsonlDiagnosisStore 审计回归（2026-09）：同日去重必须比对指纹（新数据重跑结果不得被吞）；
 * style/code 输入不得穿越存储目录；风格别名读写两侧一致收敛。
 */
class JsonlDiagnosisStoreTest {

    @TempDir
    java.nio.file.Path tmp;
    private JsonlDiagnosisStore store;

    @BeforeEach
    void setUp() {
        store = new JsonlDiagnosisStore(tmp);
    }

    private static DiagnosisResult result(String code, String style) {
        return new DiagnosisResult(code, "测试", TimeUtils.nowCn().toString(),
            DiagnosisResult.Decision.HOLD, new BigDecimal("50"), "reason",
            List.of(), "debate", "plan", "trade", "risk",
            new BigDecimal("10"), null, "", "", "", "");
    }

    /** 指定执行形态（A2 回归：区分 dag 与 pm-loop）。20 参构造：assumptions 在 orchestration 之前。 */
    private static DiagnosisResult result(String code, String style, String orchestration) {
        // 21 参 canonical 构造（orchestration 在第 19 位）——此前用 20 参构造，
        // orchestration 被硬编码 "dag"，本测试的 pm-loop 断言全部失真
        return new DiagnosisResult(code, "测试", TimeUtils.nowCn().toString(),
            DiagnosisResult.Decision.HOLD, new BigDecimal("50"), "reason",
            List.of(), "debate", "plan", "trade", "risk",
            new BigDecimal("10"), null, "", "", "", "", "",
            orchestration, List.of(), false);
    }

    /**
     * A2 回归（审计 2026-11-18-R2）：quick（pm-loop）落账但**不进正式读取面**。
     * FORMAL 只返回 DAG；ALL 返回两条且 orchestration 正确。
     */
    @Test
    void formalScopeExcludesQuickEntries() throws Exception {
        store.save(result("600519", "value", "pm-loop"), Market.CN, "value", "fp-quick");
        store.save(result("600519", "value", "dag"), Market.CN, "value", "fp-dag");

        // 默认（FORMAL）——loadLatest / loadRecent 都不得返回 quick
        var latest = store.loadLatest("600519", Market.CN, "value");
        assertTrue(latest.isPresent(), "应有正式诊断");
        assertEquals("dag", latest.get().get("orchestration"), "FORMAL 只认 DAG");

        var formalRecent = store.loadRecent("600519", Market.CN, "value", 10);
        assertEquals(1, formalRecent.size(), "FORMAL 历史不含 quick");
        assertEquals("dag", formalRecent.get(0).get("orchestration"));

        // ALL——显式请求才返回两条，且保留编排标记供 UI 标识
        var allRecent = store.loadRecent("600519", Market.CN, "value", 10,
            JsonlDiagnosisStore.DiagnosisScope.ALL);
        assertEquals(2, allRecent.size(), "ALL 返回 quick + dag");
        assertTrue(allRecent.stream().anyMatch(e -> "pm-loop".equals(e.get("orchestration"))),
            "ALL 必须保留 pm-loop 标记（前端据此显示'快速'）");

        // 今日查询同样只认 DAG（批量跳过语义）
        assertTrue(store.existsToday("600519", Market.CN, "value"), "今日有正式诊断");
        assertTrue(store.loadToday("600519", Market.CN, "value")
            .map(e -> "dag".equals(e.get("orchestration"))).orElse(false),
            "loadToday 只返回正式条目");
    }

    @Test
    void failedRunIsAuditedButNeverServedAsTodayCache() throws Exception {
        String code = "600519";
        var failed = new DiagnosisResult(code, "测试", TimeUtils.nowCn().toString(),
            DiagnosisResult.Decision.HOLD, BigDecimal.ZERO, "PM 编排异常: timeout",
            List.of(), "", "", "", "", BigDecimal.ZERO, null,
            "", "", "", "", "", "pm-loop",
            List.of(DiagnosisResult.FAILED_NODE_PM_LOOP), true);

        store.save(failed, Market.CN, "value", "fp-failed");

        assertEquals(1, historyLines(code), "失败结果仍应落账供审计");
        assertTrue(store.findCached(code, Market.CN, "value", "fp-failed").isEmpty(),
            "整跑失败不得被当日缓存命中");
        assertFalse(store.existsToday(code, Market.CN, "value"),
            "整跑失败不得算作今日已完成（批量不得跳过）");
        assertTrue(store.loadToday(code, Market.CN, "value").isEmpty(),
            "对话回显不得把失败当今日诊断");
        // 审计面仍能看到这条记录（ALL scope 的历史列表），但 latest 不返回失败
        assertEquals(1, store.loadRecent(code, Market.CN, "value", 10,
            JsonlDiagnosisStore.DiagnosisScope.ALL).size(),
            "失败记录应保留在历史账本中");
        assertTrue(store.loadLatest(code, Market.CN, "value",
            JsonlDiagnosisStore.DiagnosisScope.ALL).isEmpty(),
            "latest 查询不得把失败当最新可用诊断");
    }

    @Test
    void failedRunDoesNotBlockSameFingerprintSuccess() throws Exception {
        String code = "600519";
        String date = TimeUtils.nowCn().toString();
        var failed = new DiagnosisResult(code, "测试", date,
            DiagnosisResult.Decision.HOLD, BigDecimal.ZERO, "PM 编排异常",
            List.of(), "", "", "", "", BigDecimal.ZERO, null,
            "", "", "", "", "", "pm-loop",
            List.of(DiagnosisResult.FAILED_NODE_PM_LOOP), true);
        var success = new DiagnosisResult(code, "测试", date,
            DiagnosisResult.Decision.HOLD, new BigDecimal("55"), "重跑成功",
            List.of(), "", "", "", "", BigDecimal.ZERO, null,
            "", "", "", "", "", "pm-loop", List.of(), false);

        store.save(failed, Market.CN, "value", "fp-retry");
        store.save(success, Market.CN, "value", "fp-retry");

        assertEquals(2, historyLines(code), "失败后同指纹的成功重跑必须落账");
        assertTrue(store.findCached(code, Market.CN, "value", "fp-retry", false).isPresent(),
            "成功重跑应可被当日 quick 缓存命中");
    }

    private java.nio.file.Path root() {
        return tmp.resolve("store").resolve("diagnosis");
    }

    private long historyLines(String code) throws Exception {
        Path f = root().resolve("history").resolve("CN_" + code + ".jsonl");
        return Files.exists(f) ? Files.readAllLines(f).stream().filter(l -> !l.isBlank()).count() : 0;
    }

    @Test
    void dedup_comparesFingerprint() throws Exception {
        String code = "600519";
        store.save(result(code, null), Market.CN, "value", "fpA");
        store.save(result(code, null), Market.CN, "value", "fpA");
        assertEquals(1, historyLines(code), "同指纹重复保存应被去重");

        // 盘后数据更新 → 指纹变化 → 新结果必须落盘（旧实现：吞掉，当日每请求全价重跑）
        store.save(result(code, null), Market.CN, "value", "fpB");
        assertEquals(2, historyLines(code), "新指纹的重跑结果不得被同日去重吞掉");

        var latest = store.findCached(code, Market.CN, "value", "fpB");
        assertTrue(latest.isPresent(), "新指纹应命中最新缓存");
        assertTrue(store.findCached(code, Market.CN, "value", "fpA").isEmpty(),
            "旧指纹不得再命中");
    }

    @Test
    void styleIsCanonicalized_inPathsAndReads() throws Exception {
        String code = "000001";
        store.save(result(code, null), Market.CN, "trend", "fp1");   // 别名 → momentum

        // 目录里只允许 canonical 文件名
        try (var files = Files.list(root().resolve("index"))) {
            List<String> names = files.map(p -> p.getFileName().toString()).sorted().toList();
            assertEquals(List.of("CN_momentum.jsonl"), names);
        }
        assertTrue(store.loadLatest(code, Market.CN, "momentum").isPresent(),
            "canonical 读命中别名写入的条目");
        assertTrue(store.loadLatest(code, Market.CN, "trend").isPresent(),
            "别名读同样命中");
    }

    @Test
    void traversalInputs_cannotEscapeStoreDirs() throws Exception {
        // style 路径穿越（审计 B2：investStyle=../../../../tmp/x 可任意 .jsonl 覆写）
        store.save(result("600000", null), Market.CN, "../../evil", "fpE");
        try (var files = Files.list(root().resolve("index"))) {
            assertTrue(files.allMatch(p -> p.getFileName().toString().matches("CN_(momentum|value|garp|quant)\\.jsonl")),
                "index 目录只允许 canonical 风格文件");
        }
        // code 路径穿越（审计 B3：loadLatest/historyFile resolve）
        assertTrue(store.loadLatest("../../config", Market.CN, null).isEmpty());
        assertTrue(store.findCached("..", Market.CN, null, "x").isEmpty());
        store.save(result("../../escape", null), Market.CN, "value", "fpZ"); // 必须安全 no-op
        assertFalse(Files.exists(tmp.resolve("escape.jsonl")));
    }

    @Test
    void fingerprintReadFailureIsConservative() throws Exception {
        // 轮次 3 M4：去重守卫读失败（history 文件路径被目录顶替 → Files.readString
        // 抛 IOException）→ 保守判"已存在"——save 静默 no-op 而不是堆积重复条目
        var result = result("700001", null);
        store.save(result, Market.CN, "value");
        // 真源路径 history/CN_{code}.jsonl（JsonlDiagnosisStore.historyFile）——删文件换目录
        var historyDir = root().resolve("history");   // 单参构造 baseDir=tmp/store/diagnosis
        try (var listed = java.nio.file.Files.list(historyDir)) {
            var histFile = listed.filter(java.nio.file.Files::isRegularFile).findFirst().orElseThrow();
            // 把 history 文件路径顶替成目录 → Files.readString 抛 IOException
            java.nio.file.Files.delete(histFile);
            java.nio.file.Files.createDirectory(histFile);
            store.save(result, Market.CN, "value");
            // 保守分支：路径未被文件顶替（写步未发生——读失败保守判已存在）
            assertTrue(java.nio.file.Files.isDirectory(histFile),
                "读失败保守分支后 history 路径不应被文件顶替");
        }
    }

    @Test
    void quickCacheHitViaFormalOnlyFalse() throws Exception {
        // A2 回归钉子：quick 结果写入 orchestration=pm-loop + 指纹。
        // findCached 默认 FORMAL 会把它过滤掉 → quick 缓存永不命中（每次对话重跑）。
        // formalOnly=false 的重载不过滤——同指纹必须命中 pm-loop 条目。
        String code = "600519";
        store.save(result(code, "value", "pm-loop"), Market.CN, "value", "pmfp1");
        assertTrue(store.findCached(code, Market.CN, "value", "pmfp1", false).isPresent(),
            "formalOnly=false 必须命中 pm-loop 条目");
        assertTrue(store.findCached(code, Market.CN, "value", "pmfp1", true).isEmpty(),
            "formalOnly=true 必须排除 pm-loop 条目");
    }

    @Test
    void evidencePackRoundTripsThroughHistoryStore() throws Exception {
        var pack = new AnalysisEvidencePack("analysis-evidence-v1", "600519", "2026-12-23",
            "value", "snap-roundtrip", 77.0, 0.88, java.util.Map.of("fundamental", 80.0),
            java.util.Map.of("ROE", 3.0), java.util.List.of(), "", java.util.List.of());
        var r = result("600519", "value").withEvidencePack(pack);
        store.save(r, Market.CN, "value", "evidence-fp");
        var loaded = store.loadLatest("600519", Market.CN, "value").orElseThrow();
        var saved = AnalysisEvidencePack.fromJsonString(String.valueOf(loaded.get("evidencePack")));
        assertNotNull(saved);
        assertEquals("snap-roundtrip", saved.snapshotId());
        assertEquals(77.0, saved.compositeScore());
    }

    @Test
    void dagCacheHitViaFormalDefault() throws Exception {
        // DAG 条目走默认 formalOnly=true 的 4 参 findCached——语义不回归
        String code = "600519";
        store.save(result(code, "value", "dag"), Market.CN, "value", "dagfp1");
        assertTrue(store.findCached(code, Market.CN, "value", "dagfp1").isPresent(),
            "DAG 条目默认 FORMAL 查找必须命中");
    }

    @Test
    void assumptionsRoundTripThroughHistoryParse() throws Exception {
        var r = new DiagnosisResult("600519", "测试", TimeUtils.nowCn().toString(),
            DiagnosisResult.Decision.HOLD, new BigDecimal("50"), "reason",
            List.of(), "debate", "plan", "trade", "risk", new BigDecimal("10"),
            null, "key", "dissent", "invalidation", "basis",
            "- 需求稳定\n- 库存健康", "dag", List.of(), false);
        store.save(r, Market.CN, "value", "assumption-fp");
        var loaded = store.loadLatest("600519", Market.CN, "value").orElseThrow();
        assertEquals("- 需求稳定\n- 库存健康", loaded.get("assumptions"),
            "parseEntry whitelist must not drop assumptions used by ReportV2");
    }
}
