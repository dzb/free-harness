package com.jujin.harness.app.backtest;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestResult;
import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.dsl.MarketFactorDataProvider;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.run.DefaultFactorRunService;
import com.jujin.harness.factor.run.FactorRunRequest;
import com.jujin.harness.factor.run.FactorRunState;
import com.jujin.harness.factor.run.FactorRunStatus;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.factor.score.DefaultCustomFactorScorer;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.FactorPanelRevision;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.UniverseSnapshotService;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.BacktestRunRepository;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.momentum.MomentumPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5b 完整回测端到端：真实 K 线/因子表/基准指数 + 参数化 DSL 因子
 * factor_run → custom 面板 → BacktestRunService（profileId+fingerprint+params）
 * → BacktestEngine 结果 / profilePin / 落盘 / 参数回测差异。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CustomProfileBacktestE2ETest {

    private static final int STOCK_COUNT = 25;
    private static final String REF = "custom:wf@1";

    @TempDir
    Path dir;

    private Map<String, String> previous;

    @BeforeEach
    void sandbox() {
        previous = new LinkedHashMap<>();
        for (String key : List.of("harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir", "freeway.db.url",
            "freeway.db.username", "freeway.db.password",
            "background.backtest.concurrency", "background.backtest.minIntervalMs")) {
            previous.put(key, System.getProperty(key));
        }
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("background.backtest.concurrency", "1");
        System.setProperty("background.backtest.minIntervalMs", "0");
    }

    @AfterEach
    void restore() throws Exception {
        awaitGuardReleased();
        if (previous == null) return;
        for (var e : previous.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static void awaitGuardReleased() throws Exception {
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end && BacktestGuard.isRunning()) {
            Thread.sleep(20);
        }
    }

    private static List<LocalDate> tradingDates() {
        var out = new ArrayList<LocalDate>();
        LocalDate d = LocalDate.parse("2024-09-02");
        LocalDate end = LocalDate.parse("2026-06-30");
        while (!d.isAfter(end)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
            d = d.plusDays(1);
        }
        return out;
    }

    private static String code(int i) {
        return String.format("%06d", 600001 + i);
    }

    private static double dailyReturn(int stockIndex, int dayIndex) {
        if (stockIndex < 13) {
            int cycle = dayIndex % 10;
            return cycle >= 7 ? 0.009 + stockIndex * 0.0001 : 0.0;
        }
        return 0.005 + stockIndex * 0.0001;
    }

    private static List<String> orderCodes(Map<String, Object> resultJson) {
        var codes = new LinkedHashSet<String>();
        if (!(resultJson.get("records") instanceof List<?> records)) return List.of();
        for (Object r : records) {
            if (!(r instanceof Map<?, ?> record)) continue;
            if (!(record.get("orders") instanceof List<?> orders)) continue;
            for (Object o : orders) {
                if (!(o instanceof Map<?, ?> order)) continue;
                Object c = order.get("code");
                if (c != null) codes.add(String.valueOf(c));
            }
        }
        return List.copyOf(codes);
    }

    private static Map<String, Object> profilePin(Map<String, Object> resultJson) {
        Object pin = resultJson.get("profilePin");
        assertTrue(pin instanceof Map<?, ?>, "result JSON 缺少 profilePin: " + resultJson.keySet());
        @SuppressWarnings("unchecked")
        var m = (Map<String, Object>) pin;
        return m;
    }

    private static void assertPin(Map<String, Object> pin, String fingerprint, int w) {
        assertEquals("e2e_profile", pin.get("profileId"));
        assertEquals(fingerprint, pin.get("fingerprint"));
        @SuppressWarnings("unchecked")
        var weights = (Map<String, Object>) pin.get("weights");
        assertEquals(1.0, ((Number) weights.get(REF)).doubleValue(), 1e-9);
        @SuppressWarnings("unchecked")
        var params = (Map<String, Object>) pin.get("params");
        @SuppressWarnings("unchecked")
        var refParams = (Map<String, Object>) params.get(REF);
        assertNotNull(refParams, "profilePin.params 应为 per-ref 形状: " + params);
        assertEquals(w, ((Number) refParams.get("w")).intValue());
        @SuppressWarnings("unchecked")
        var refs = (List<Map<String, Object>>) pin.get("refs");
        var ref = refs.stream().filter(r -> REF.equals(r.get("ref"))).findFirst().orElseThrow();
        assertEquals(1, ((Number) ref.get("version")).intValue());
        assertEquals(CustomFactorPanelStore.paramsHash(Map.of("w", w)), ref.get("paramsHash"));
        assertEquals("VALIDATED", ref.get("status"));
        assertNotNull(ref.get("sourceHash"));
        assertNotNull(ref.get("dslVersion"));
        assertNotNull(ref.get("fieldRegistry"));
    }

    @Test
    void parameterizedCustomFactorRunsFullBacktestWithProfilePinAndPersistence() throws Exception {
        List<LocalDate> dates = tradingDates();
        int startIdx = -1;
        for (int i = 0; i < dates.size(); i++) {
            if (!dates.get(i).isBefore(LocalDate.parse("2026-03-02")) && i % 10 == 9) {
                startIdx = i;
                break;
            }
        }
        assertTrue(startIdx > 0, "找不到合适周期起点");
        int endIdx = startIdx + 25;
        LocalDate startDate = dates.get(startIdx);
        LocalDate endDate = dates.get(endIdx);
        assertTrue(!startDate.minusDays(460).isBefore(dates.get(0)),
            "数据起点必须覆盖回测回看 460 天");

        // 写股票索引缓存（非 ST）。
        Path cacheDir = DataLayout.cacheDir();
        Files.createDirectories(cacheDir);
        var stocks = new StringBuilder();
        for (int i = 0; i < STOCK_COUNT; i++) {
            stocks.append("{\"code\":\"").append(code(i))
                .append("\",\"name\":\"测试股票").append(i)
                .append("\",\"market\":\"CN\",\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
        }
        Files.writeString(cacheDir.resolve("stocks.jsonl"), stocks.toString());

        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var factorStore = new AdjustmentFactorStore(db);
            var kline = new KLineStore(db, factorStore);
            var fin = new FundamentalsStore(db);
            var indexStore = new IndexKLineStore(db);

            // 合成 25 只股票与基准指数日线（raw/NONE + factor=1）。
            List<LocalDate> usedDates = dates.subList(0, endIdx + 1);
            for (int i = 0; i < STOCK_COUNT; i++) {
                String c = code(i);
                var bars = new ArrayList<KLineBar>();
                var factors = new ArrayList<AdjustmentFactorStore.Factor>();
                double close = 10.0 + i * 0.5;
                LocalDate prevDate = null;
                for (int idx = 0; idx < usedDates.size(); idx++) {
                    LocalDate d = usedDates.get(idx);
                    if (prevDate != null) close = close * (1.0 + dailyReturn(i, idx));
                    prevDate = d;
                    BigDecimal price = BigDecimal.valueOf(close).setScale(4, java.math.RoundingMode.HALF_UP);
                    long volume = 5_000_000L;
                    BigDecimal amount = price.multiply(BigDecimal.valueOf(volume))
                        .setScale(2, java.math.RoundingMode.HALF_UP);
                    bars.add(new KLineStore.Bar(d, price, price, price, price, volume, amount,
                        KLineStore.ADJUST_NONE));
                    factors.add(new AdjustmentFactorStore.Factor(d, BigDecimal.ONE));
                }
                assertEquals(bars.size(), kline.upsert(bars, c, Market.CN,
                    KLineStore.Period.DAILY, KLineStore.ADJUST_NONE));
                assertTrue(factorStore.upsertFactors(c, Market.CN, factors) > 0);
            }
            var indexBars = new ArrayList<KLineBar>();
            for (int idx = 0; idx < usedDates.size(); idx++) {
                double close = 1000.0 * Math.pow(1.0015, idx);
                BigDecimal p = BigDecimal.valueOf(close).setScale(4, java.math.RoundingMode.HALF_UP);
                indexBars.add(new IndexKLineStore.Bar(usedDates.get(idx), p, p, p, p, 10_000_000L));
            }
            assertTrue(indexStore.upsert("SH000905", indexBars) > 0);

            var index = new StockInfoIndex(null);
            assertEquals(STOCK_COUNT, index.allCnCodes().size());
            var news = new NewsCache();
            var flow = new FundFlowCache();
            var sector = new SectorHeatService();
            var factorEngine = new FactorEngine(kline, fin, flow, news, sector, null);

            // 参数化 DSL 因子。
            var registry = new FactorDslRegistry(DataLayout.factorsDir());
            String source = "factor wf { params: { w: int = 3 [1, 10]; } "
                + "value: ts_mean(return_1d, $w); normalize: rank; }";
            var draft = registry.createDraft("wf", "wf", "", source, List.of(), "e2e");
            assertTrue(draft.ok(), draft.code() + " " + draft.message());
            assertTrue(registry.markValidated("wf", 1, "e2e").ok());
            var artifact = registry.resolve(REF);
            assertNotNull(artifact);

            var panelStore = new CustomFactorPanelStore(
                DataLayout.factorsDir().resolve("values/panels"), registry,
                () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
            var mfdp = new MarketFactorDataProvider(kline, fin, factorStore,
                () -> index.allCnCodes());
            var runService = new DefaultFactorRunService(registry, mfdp,
                DataLayout.factorsDir().resolve("values"), panelStore);

            // 真实 factor_run 生成 w=3 与 w=10 面板。
            for (int w : List.of(3, 10)) {
                String runId = runService.submit(new FactorRunRequest(REF,
                    startDate.toString(), endDate.toString(), "CN", Map.of("w", w), List.of()));
                FactorRunStatus st = awaitTerminal(runService, runId);
                assertEquals(FactorRunState.COMPLETED, st.state(),
                    "factor_run w=" + w + " 应完成: " + st);
                assertEquals(1.0, st.progress());
                var key = panelStore.key(REF, Map.of("w", w), "CN");
                assertTrue(panelStore.has(key, startDate.toString()),
                    "factor_run 应通过真实路径写出面板: w=" + w + " " + startDate);
                assertTrue(panelStore.read(key, startDate.toString()).size() >= 20,
                    "面板截面应覆盖全部股票: w=" + w);
            }

            var profiles = new CustomScoringProfileStore(
                DataLayout.factorsDir().resolve("profiles"));
            var profile = new CustomScoringProfile("e2e_profile", "E2E",
                Map.of(REF, 1.0));
            profiles.create(profile);
            String fingerprint = CustomScoringProfileStore.fingerprint(profile);

            var engine = new BacktestEngine();
            var marketData = new KLineMarketDataAccess(kline, indexStore, index, sector);
            var serializer = new BacktestResultWriter(DataLayout.dataRoot());
            var plugin = new MomentumPlugin(index, factorEngine, kline, fin, sector, null);
            var pluginRegistry = new StrategyPluginRegistry(() -> List.of(plugin));
            var runStore = new BacktestRunRepository(db);
            var service = new BacktestRunService(engine, marketData, serializer, null,
                pluginRegistry, runStore, new UniverseSnapshotService(index, null),
                fin, 20, profiles, registry, new DefaultCustomFactorScorer(), panelStore);

            awaitGuardReleased();
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("strategy", "momentum");
            req.put("start", startDate.toString());
            req.put("end", endDate.toString());
            req.put("capital", 1_000_000);
            req.put("profileId", "e2e_profile");
            req.put("profileFingerprint", fingerprint);
            req.put("params", Map.of("w", 3));

            Path customCacheDir = DataLayout.outputsDir().resolve("score-cache").resolve("custom");
            int cacheBefore = countJsonl(customCacheDir);

            var job = service.submit(req);
            var done = awaitJob(service, job.id());
            assertEquals("completed", done.status(),
                "回测 job 应 completed: status=" + done.status() + " error=" + done.error());
            assertNotNull(done.result(), "completed job 应带 result");
            assertTrue(done.result().get("records") instanceof List<?> recs && !recs.isEmpty(),
                "records 不得为空");
            var metrics = (Map<?, ?>) done.result().get("metrics");
            assertTrue(((Number) metrics.get("totalTrades")).intValue() > 0,
                "真实策略应产生至少一笔交易: metrics=" + metrics);

            var pin3 = profilePin(done.result());
            assertPin(pin3, fingerprint, 3);

            var runRow = runStore.findById(job.id()).orElseThrow();
            assertEquals("completed", String.valueOf(runRow.get("status")));
            String resultFile = String.valueOf(runRow.get("result_file"));
            assertNotNull(resultFile);
            Path persisted = Path.of(resultFile);
            assertTrue(Files.isRegularFile(persisted), "落盘结果文件应存在: " + persisted);
            var persistedJson = JsonUtils.parseObject(Files.readString(persisted,
                StandardCharsets.UTF_8));
            assertNotNull(persistedJson);
            var persistedPin = persistedJson.getObject("profilePin");
            assertNotNull(persistedPin, "落盘 JSON 必须含 profilePin");
            assertEquals("e2e_profile", persistedPin.getString("profileId"));
            assertEquals(fingerprint, persistedPin.getString("fingerprint"));
            assertEquals(3, persistedPin.getObject("params").getObject(REF).getInt("w"));
            assertTrue(runRow.get("content_hash") != null
                && !String.valueOf(runRow.get("content_hash")).isBlank());

            int cacheAfterW3 = countJsonl(customCacheDir);
            assertTrue(cacheAfterW3 > cacheBefore,
                "custom 评分缓存应在 outputs/score-cache/custom/ 生成");

            var orders3 = orderCodes(done.result());
            assertFalse(orders3.isEmpty(), "records 应包含成交订单");
            assertTrue(orders3.contains(code(12)),
                "w=3 首轮应选中短窗爆发组头部 " + code(12) + ": " + orders3);

            // 回测提交登记 historical（backtest-run），不得登记 active。
            var usageAfterJob = registry.usageReport("wf", 1);
            @SuppressWarnings("unchecked")
            var histAfterJob = (List<Map<String, Object>>) usageAfterJob.get("historical");
            var jobBacktestRefs = histAfterJob.stream()
                .filter(h -> "backtest-run".equals(h.get("kind")))
                .map(h -> String.valueOf(h.get("ref"))).toList();
            assertEquals(List.of("backtest:" + job.id()), jobBacktestRefs,
                "带 profile 的 job 只登记一条 backtest:<jobId> historical，不得有 sync 额外记录: "
                    + jobBacktestRefs);
            assertTrue(histAfterJob.stream().noneMatch(h ->
                    String.valueOf(h.get("ref")).startsWith("backtest:sync-")),
                "异步 job 不得登记 backtest:sync-*: " + histAfterJob);
            @SuppressWarnings("unchecked")
            var activeAfterJob = (List<Map<String, Object>>) usageAfterJob.get("active");
            assertTrue(activeAfterJob.stream().noneMatch(h -> "backtest-run".equals(h.get("kind"))),
                "backtest 引用不得登记为 active: " + activeAfterJob);
            int histBeforeSync = histAfterJob.size();

            awaitGuardReleased();
            Map<String, Object> req10 = new LinkedHashMap<>(req);
            req10.put("params", Map.of("w", 10));
            BacktestResult result10 = service.execute(req10);
            var json10 = result10.toJson();
            var pin10 = profilePin(json10);
            assertPin(pin10, fingerprint, 10);
            assertNotEquals(
                ((Map<?, ?>) ((List<?>) pin3.get("refs")).get(0)).get("paramsHash"),
                ((Map<?, ?>) ((List<?>) pin10.get("refs")).get(0)).get("paramsHash"),
                "w=3 与 w=10 的 ref paramsHash 必须不同");

            var orders10 = orderCodes(json10);
            assertFalse(orders10.isEmpty(), "w=10 回测也应产生交易");
            assertTrue(orders10.contains(code(24)),
                "w=10 首轮应选中长窗稳定组头部 " + code(24) + ": " + orders10);
            assertNotEquals(Set.copyOf(orders3), Set.copyOf(orders10),
                "不同参数应命中不同股票排名/交易: w3=" + orders3 + " w10=" + orders10);
            assertTrue(countJsonl(customCacheDir) > cacheAfterW3,
                "w=10 应生成独立 custom 评分缓存文件");

            var usageAfterSync = registry.usageReport("wf", 1);
            @SuppressWarnings("unchecked")
            var histAfterSync = (List<Map<String, Object>>) usageAfterSync.get("historical");
            assertTrue(histAfterSync.size() > histBeforeSync,
                "同步 execute 带 profile pin 也应登记 historical: " + histAfterSync);
            @SuppressWarnings("unchecked")
            var activeAfterSync = (List<Map<String, Object>>) usageAfterSync.get("active");
            assertTrue(activeAfterSync.stream().noneMatch(h -> "backtest-run".equals(h.get("kind"))),
                "backtest 引用不得登记为 active: " + activeAfterSync);
        } finally {
            db.close();
        }
    }

    private static int countJsonl(Path dir) throws Exception {
        if (!Files.isDirectory(dir)) return 0;
        try (var files = Files.list(dir)) {
            return (int) files.filter(p -> p.getFileName().toString().endsWith(".jsonl")).count();
        }
    }

    private static FactorRunStatus awaitTerminal(DefaultFactorRunService svc, String runId) {
        long end = System.currentTimeMillis() + 60_000;
        FactorRunStatus last = null;
        while (System.currentTimeMillis() < end) {
            last = svc.status(runId);
            assertNotNull(last);
            if (last.state() == FactorRunState.COMPLETED || last.state() == FactorRunState.FAILED
                || last.state() == FactorRunState.CANCELLED) return last;
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("factor_run 未在超时内结束: " + last);
        return last;
    }

    private static BacktestRunService.Job awaitJob(BacktestRunService svc, String jobId) {
        long end = System.currentTimeMillis() + 120_000;
        BacktestRunService.Job last = null;
        while (System.currentTimeMillis() < end) {
            last = svc.get(jobId).orElse(null);
            if (last != null && ("completed".equals(last.status())
                || "failed".equals(last.status()) || "stopped".equals(last.status())
                || "cancelled".equals(last.status()))) return last;
            try { Thread.sleep(50); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("回测 job 未在超时内结束: " + last);
        return last;
    }
}
