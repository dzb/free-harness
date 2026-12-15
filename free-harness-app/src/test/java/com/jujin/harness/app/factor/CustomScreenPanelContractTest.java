package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.agent.ability.Ability;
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
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.db.BatchReadPool;
import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5c-1 筛选接入 PIT 面板 + params：真实 factor_run 写面板 → DefaultCustomScreenService 读取；
 * 以及 /api/screen/factor 与 screen_factor 的 params 契约。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CustomScreenPanelContractTest {

    private static final int N = 25;
    private static final LocalDate D1 = LocalDate.parse("2026-12-01");
    private static final LocalDate D2 = LocalDate.parse("2026-12-02");
    private static final String REF = "custom:fa@1";
    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

    private static String code(int i) { return String.format("%06d", 600001 + i); }

    private static Map<String, String> sandbox(Path dir) {
        var previous = new LinkedHashMap<String, String>();
        for (String key : MANAGED) previous.put(key, System.getProperty(key));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        System.setProperty("LLM_API_KEY", "sk-test");
        return previous;
    }

    private static void restore(Map<String, String> previous) {
        for (var e : previous.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static double dailyReturn(int stockIndex, int dayIndex) {
        if (stockIndex < 13) {
            return dayIndex % 5 >= 3 ? 0.009 + stockIndex * 0.0001 : 0.0;
        }
        return 0.005 + stockIndex * 0.0001;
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

    private static void assertStats(Map<String, Object> body) {
        for (String key : List.of("scanned", "scored", "skipped", "errors", "dbRejected")) {
            assertNotNull(body.get(key), "响应缺少统计字段 " + key + ": " + body);
            assertTrue(body.get(key) instanceof Number, key + " 应为数字: " + body.get(key));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void defaultScreenServiceReadsFactorRunPanelsByParamsWithPit(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        BatchReadPool pool = null;
        Database shared = null;
        try {
            Path cacheDir = DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            var stocks = new StringBuilder();
            for (int i = 0; i < N; i++) {
                stocks.append("{\"code\":\"").append(code(i))
                    .append("\",\"name\":\"测试股票").append(i)
                    .append("\",\"market\":\"CN\",\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
            }
            Files.writeString(cacheDir.resolve("stocks.jsonl"), stocks.toString());

            Path dbFile = DataLayout.marketDb();
            Files.createDirectories(dbFile.getParent());
            shared = Database.create(PoolConfig.defaults(
                DataLayout.sqliteUrl(dbFile), "sa", ""));
            var factorStore = new AdjustmentFactorStore(shared);
            var kline = new KLineStore(shared, factorStore);
            var fin = new FundamentalsStore(shared);
            var dates = new ArrayList<LocalDate>();
            LocalDate d = D2.minusDays(159);
            for (int i = 0; i < 160; i++) dates.add(d.plusDays(i));
            for (int i = 0; i < N; i++) {
                String c = code(i);
                var bars = new ArrayList<KLineBar>();
                var factors = new ArrayList<AdjustmentFactorStore.Factor>();
                double close = 10.0 + i * 0.5;
                for (int j = 0; j < dates.size(); j++) {
                    LocalDate date = dates.get(j);
                    if (j > 0) close = close * (1.0 + dailyReturn(i, j));
                    BigDecimal p = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
                    long vol = 5_000_000L;
                    BigDecimal amount = p.multiply(BigDecimal.valueOf(vol))
                        .setScale(2, RoundingMode.HALF_UP);
                    bars.add(new KLineStore.Bar(date, p, p, p, p, vol, amount,
                        KLineStore.ADJUST_NONE));
                    factors.add(new AdjustmentFactorStore.Factor(date, BigDecimal.ONE));
                }
                assertTrue(kline.upsert(bars, c, Market.CN, KLineStore.Period.DAILY,
                    KLineStore.ADJUST_NONE) > 0);
                assertTrue(factorStore.upsertFactors(c, Market.CN, factors) > 0);
            }

            var registry = new FactorDslRegistry(DataLayout.factorsDir());
            var draft = registry.createDraft("fa", "fa", "",
                "factor fa { params: { w: int = 2 [1, 10]; } "
                    + "value: ts_mean(return_1d, $w); normalize: rank; }",
                List.of(), "u");
            assertTrue(draft.ok(), draft.code() + " " + draft.message());
            assertTrue(registry.markValidated("fa", 1, "v").ok());
            var panels = new CustomFactorPanelStore(
                DataLayout.factorsDir().resolve("values/panels"), registry,
                () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
            var index = new StockInfoIndex(null);
            var provider = new MarketFactorDataProvider(kline, fin, factorStore,
                () -> index.allCnCodes());
            var runService = new DefaultFactorRunService(registry, provider,
                DataLayout.factorsDir().resolve("values"), panels);
            for (int w : List.of(2, 5)) {
                String runId = runService.submit(new FactorRunRequest(REF,
                    D1.toString(), D2.toString(), "CN", Map.of("w", w), List.of()));
                var st = awaitTerminal(runService, runId);
                assertEquals(FactorRunState.COMPLETED, st.state(), "factor_run w=" + w + ": " + st);
                var key = panels.key(REF, Map.of("w", w), "CN");
                assertTrue(panels.has(key, D2.toString()), "w=" + w + " 面板应落盘");
            }

            pool = new BatchReadPool();
            var poolKline = pool.klineStore();
            var poolFin = pool.fundamentalsStore();
            var news = new NewsCache();
            var flow = new FundFlowCache();
            var sector = new SectorHeatService();
            var factorEngine = new FactorEngine(poolKline, poolFin, flow, news, sector, null);
            assertEquals(N, index.allCnCodes().size());
            var batch = new BatchScoreEngine(index, factorEngine, pool, null, sector);
            var profiles = new CustomScoringProfileStore(DataLayout.factorsDir().resolve("profiles"));
            profiles.create(new CustomScoringProfile("pscreen", "pscreen", Map.of(REF, 1.0)));
            profiles.create(new CustomScoringProfile("pbuiltin", "pbuiltin",
                Map.of("momentum", 1.0)));
            var service = new DefaultCustomScreenService(profiles, batch,
                new DefaultCustomFactorScorer(), panels);

            var r2 = service.screen("pscreen", D2.toString(), null, null, Map.of("w", 2));
            assertNotNull(r2);
            assertEquals("pscreen", r2.get("profileId"));
            assertEquals(D2.toString(), r2.get("date"));
            int matched2 = ((Number) r2.get("matched")).intValue();
            assertTrue(matched2 > 0, "w=2 应筛选出结果: " + r2);
            var rows2 = (List<Map<String, Object>>) r2.get("rows");
            assertFalse(rows2.isEmpty());
            assertEquals(code(12), rows2.get(0).get("code"),
                "w=2 D2 头部应为短窗爆发组最高 " + code(12) + ": " + rows2);
            assertEquals(1.0, ((Number) rows2.get(0).get("coverage")).doubleValue(), 1e-9);
            assertTrue(((List<?>) rows2.get(0).get("missing")).isEmpty());
            for (int i = 1; i < rows2.size(); i++) {
                assertTrue(((Number) rows2.get(i - 1).get("score")).doubleValue()
                    >= ((Number) rows2.get(i).get("score")).doubleValue(), "rows 应按 score 降序");
            }
            assertStats(r2);

            var r5 = service.screen("pscreen", D2.toString(), null, null, Map.of("w", 5));
            assertNotNull(r5);
            assertTrue(((Number) r5.get("matched")).intValue() > 0);
            var rows5 = (List<Map<String, Object>>) r5.get("rows");
            assertEquals(code(24), rows5.get(0).get("code"),
                "w=5 D2 头部应为长窗稳定组最高 " + code(24) + ": " + rows5);
            assertNotEquals(rows2, rows5, "w=2 与 w=5 面板不同，rows 必须不同");
            assertStats(r5);

            var perRef = service.screen("pscreen", D2.toString(), null, null,
                Map.of(REF, Map.of("w", 2)));
            assertEquals(rows2, perRef.get("rows"), "per-ref params 应与扁平等价");

            // 无该日面板（D3）→ 不读 D2 future/latest，全部 partial 被过滤。
            var d3 = service.screen("pscreen", D2.plusDays(1).toString(), null, null,
                Map.of("w", 2));
            assertEquals(0, ((Number) d3.get("matched")).intValue(), "无面板日期 matched 应为 0: " + d3);
            assertTrue(((List<?>) d3.get("rows")).isEmpty());
            assertStats(d3);

            // limit 与 4 参默认委托。
            var limited = service.screen("pscreen", D2.toString(), null, 2, Map.of("w", 2));
            assertEquals(2, ((List<?>) limited.get("rows")).size());
            assertEquals(matched2, ((Number) limited.get("matched")).intValue());
            var legacy = service.screen("pscreen", D2.toString(), null, null);
            assertEquals(0, ((Number) legacy.get("matched")).intValue(),
                "4 参默认空 params 读 {} 面板（未生成）→ matched=0");
            assertStats(legacy);

            var badRange = assertThrows(IllegalArgumentException.class, () ->
                service.screen("pscreen", D2.toString(), null, null,
                    Map.of(REF, Map.of("w", 999))));
            assertTrue(badRange.getMessage().contains("超出范围"), badRange.getMessage());
            var badUnknown = assertThrows(IllegalArgumentException.class, () ->
                service.screen("pscreen", D2.toString(), null, null,
                    Map.of(REF, Map.of("zzz", 1))));
            assertTrue(badUnknown.getMessage().contains("未知参数"), badUnknown.getMessage());
            var badMix = assertThrows(IllegalArgumentException.class, () ->
                service.screen("pscreen", D2.toString(), null, null,
                    Map.of("w", 2, REF, Map.of("w", 2))));
            assertTrue(badMix.getMessage().contains("混用"), badMix.getMessage());
            var badBuiltin = assertThrows(IllegalArgumentException.class, () ->
                service.screen("pbuiltin", D2.toString(), null, null, Map.of("k", 1)));
            assertTrue(badBuiltin.getMessage().contains("无 custom"), badBuiltin.getMessage());
            assertThrows(IllegalArgumentException.class, () ->
                service.screen("pscreen", "2099-01-01", null, null, Map.of("w", 2)),
                "未来日期必须拒绝");
            assertNull(service.screen("missing", D2.toString(), null, null, Map.of("w", 2)));
        } finally {
            if (pool != null) pool.close();
            if (shared != null) try { shared.close(); } catch (Exception ignored) { }
            restore(previous);
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String json) {
        return URLEncoder.encode(json, StandardCharsets.UTF_8);
    }

    private static com.jujin.freeway.boot.AppRuntime startApp(Path dir) throws Exception {
        Path cacheDir = DataLayout.cacheDir();
        Files.createDirectories(cacheDir);
        Files.writeString(cacheDir.resolve("stocks.jsonl"),
            "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
        return com.jujin.freeway.boot.FreewayApp.create(
                new com.jujin.harness.app.AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new com.jujin.freeway.db.DbModule(),
                new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(),
                new com.jujin.harness.app.ops.OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new com.jujin.freeway.flow.FlowModule(),
                new com.jujin.freeway.http.HttpModule())
            .config(com.jujin.harness.app.AppConfigLoader.load(
                com.jujin.harness.app.AgentApp.class.getClassLoader()))
            .autoDiscovery(false)
            .start();
    }

    @Test
    void httpAndToolAcceptParamsAndValidateInvalidInputs(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        Database shared = null;
        try {
            var registry = new FactorDslRegistry(DataLayout.factorsDir());
            var draft = registry.createDraft("fa", "fa", "",
                "factor fa { params: { w: int = 2 [1, 10]; } "
                    + "value: ts_mean(return_1d, $w); }", List.of(), "u");
            assertTrue(draft.ok(), draft.code() + " " + draft.message());
            assertTrue(registry.markValidated("fa", 1, "v").ok());

            // 真实 K 线/因子数据 + 已写面板：HTTP 与工具必须读到 rows/matched。
            LocalDate panelDate = LocalDate.parse("2026-12-01");
            Path dbFile = DataLayout.marketDb();
            Files.createDirectories(dbFile.getParent());
            shared = Database.create(PoolConfig.defaults(
                DataLayout.sqliteUrl(dbFile), "sa", ""));
            var factorStore = new AdjustmentFactorStore(shared);
            var kline = new KLineStore(shared, factorStore);
            new FundamentalsStore(shared);
            var bars = new ArrayList<KLineBar>();
            var factors = new ArrayList<AdjustmentFactorStore.Factor>();
            double close = 10.0;
            LocalDate d0 = panelDate.minusDays(159);
            for (int i = 0; i < 160; i++) {
                LocalDate date = d0.plusDays(i);
                close = close * 1.003;
                BigDecimal p = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
                long vol = 5_000_000L;
                BigDecimal amount = p.multiply(BigDecimal.valueOf(vol))
                    .setScale(2, RoundingMode.HALF_UP);
                bars.add(new KLineStore.Bar(date, p, p, p, p, vol, amount,
                    KLineStore.ADJUST_NONE));
                factors.add(new AdjustmentFactorStore.Factor(date, BigDecimal.ONE));
            }
            kline.upsert(bars, "600519", Market.CN, KLineStore.Period.DAILY,
                KLineStore.ADJUST_NONE);
            factorStore.upsertFactors("600519", Market.CN, factors);
            var seededPanels = new CustomFactorPanelStore(
                DataLayout.factorsDir().resolve("values/panels"), registry,
                () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
            seededPanels.write(seededPanels.key(REF, Map.of("w", 2), "CN"),
                panelDate.toString(), Map.of("600519", 88.0));

            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            assertEquals(201, post(port, "/api/factors/profiles",
                "{\"id\":\"pfa\",\"name\":\"pfa\",\"weights\":{\"custom:fa@1\":1}}").statusCode());
            assertEquals(201, post(port, "/api/factors/profiles",
                "{\"id\":\"pbuiltin\",\"name\":\"pb\",\"weights\":{\"momentum\":1}}").statusCode());

            String base = "/api/screen/factor?profileId=pfa&date=2026-12-01&params=";
            var okFlat = get(port, base + enc("{\"w\":2}"));
            assertEquals(200, okFlat.statusCode(), okFlat.body());
            var okBody = JsonUtils.parseObject(okFlat.body());
            assertEquals("pfa", okBody.getString("profileId"));
            assertEquals("2026-12-01", okBody.getString("date"));
            assertEquals(1, okBody.getInt("matched"), "HTTP 应读到已写面板并返回 matched=1: " + okFlat.body());
            var okRows = okBody.getArray("rows");
            assertNotNull(okRows);
            assertEquals(1, okRows.size());
            var okRow = okRows.getObject(0);
            assertEquals("600519", okRow.getString("code"));
            assertEquals(88.0, okRow.getDouble("score"), 1e-9);
            assertEquals(1.0, okRow.getDouble("coverage"), 1e-9);
            assertStats(okBody.toMap());

            var okPerRef = get(port, base + enc("{\"custom:fa@1\":{\"w\":2}}"));
            assertEquals(200, okPerRef.statusCode(), okPerRef.body());
            var perRefBody = JsonUtils.parseObject(okPerRef.body());
            assertEquals(1, perRefBody.getInt("matched"), okPerRef.body());
            assertEquals("600519",
                perRefBody.getArray("rows").getObject(0).getString("code"));

            for (String bad : List.of(
                    "not-json",
                    "[1,2]",
                    "{\"w\":null}",
                    "{\"custom:fa@1\":{\"zzz\":1}}",
                    "{\"custom:fa@1\":{\"w\":999}}",
                    "{\"w\":2,\"custom:fa@1\":{\"w\":2}}")) {
                var resp = get(port, base + enc(bad));
                assertEquals(400, resp.statusCode(), "非法 params 应 400: " + bad + " → " + resp.body());
                var body = JsonUtils.parseObject(resp.body());
                assertTrue(body != null && body.getBoolean("ok") != null
                    && !body.getBoolean("ok"), "400 响应应为 {ok:false,error}: " + resp.body());
                assertNotNull(body.getString("error"), resp.body());
            }
            var badUnknown = get(port, base + enc("{\"custom:fa@1\":{\"zzz\":1}}"));
            assertTrue(badUnknown.body().contains("未知参数"), badUnknown.body());
            var badRange = get(port, base + enc("{\"custom:fa@1\":{\"w\":999}}"));
            assertTrue(badRange.body().contains("超出范围"), badRange.body());

            var noCustom = get(port, "/api/screen/factor?profileId=pbuiltin&date=2026-12-01&params="
                + enc("{\"k\":1}"));
            assertEquals(400, noCustom.statusCode(), noCustom.body());
            assertTrue(noCustom.body().contains("无 custom"), noCustom.body());

            var future = get(port, "/api/screen/factor?profileId=pfa&date=2099-01-01&params="
                + enc("{\"w\":2}"));
            assertEquals(400, future.statusCode(), future.body());
            assertEquals(404, get(port, "/api/screen/factor?profileId=missing&date=2026-12-01"
                + "&params=" + enc("{\"w\":2}")).statusCode());

            var service = app.get(CustomScreenService.class);
            var tool = new FactorRunAbility(null, service)
                .tools(Ability.Bindings.NONE).stream()
                .filter(t -> t.name().equals("screen_factor")).findFirst().orElseThrow();
            Object props = tool.inputSchemaMap().get("properties");
            assertTrue(((Map<?, ?>) props).keySet().stream().map(String::valueOf).toList()
                .containsAll(List.of("profileId", "date", "params")));
            var reply = tool.executeReply(JsonUtils.parseObject(
                "{\"profileId\":\"pfa\",\"date\":\"2026-12-01\",\"params\":{\"w\":2}}"));
            assertTrue(reply.ok(), reply.text());
            var toolBody = JsonUtils.parseObject(reply.text());
            assertEquals("pfa", toolBody.getString("profileId"));
            assertEquals(1, toolBody.getInt("matched"), "工具应读到真实面板: " + reply.text());
            assertEquals("600519",
                toolBody.getArray("rows").getObject(0).getString("code"));
            assertEquals(88.0, toolBody.getArray("rows").getObject(0).getDouble("score"), 1e-9);
            assertStats(toolBody.toMap());

            var badTool = tool.executeReply(JsonUtils.parseObject(
                "{\"profileId\":\"pfa\",\"date\":\"2026-12-01\","
                    + "\"params\":{\"custom:fa@1\":{\"w\":999}}}"));
            assertFalse(badTool.ok(), "工具非法 params 应失败: " + badTool.text());
            assertTrue(badTool.text().contains("超出范围"), badTool.text());

            var face = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                    Ability.Bindings.of(Map.of("market", com.jujin.harness.market.Market.CN,
                        "account", "default", "userId", "e5c-face")));
            assertEquals(89, face.tools().size(), "chat 工具面仍应 89");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            if (shared != null) try { shared.close(); } catch (Exception ignored) { }
            restore(previous);
        }
    }

    @Test
    void nullPanelsWithCustomRefsReportsPanelNotRegistry(@TempDir Path dir) {
        var profiles = new CustomScoringProfileStore(dir.resolve("profiles"));
        try {
            profiles.create(new CustomScoringProfile("pfa", "pfa", Map.of(REF, 1.0)));
        } catch (Exception e) {
            fail(e);
        }
        var service = new DefaultCustomScreenService(profiles, null,
            new DefaultCustomFactorScorer(), null);
        var ex = assertThrows(IllegalArgumentException.class, () ->
            service.screen("pfa", LocalDate.now().minusDays(1).toString(), null, null, Map.of()));
        assertTrue(ex.getMessage().contains("面板")
                || ex.getMessage().toLowerCase().contains("panel"), ex.getMessage());
        assertFalse(ex.getMessage().contains("因子注册表未配置"), ex.getMessage());
    }
}
