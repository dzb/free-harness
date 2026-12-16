package com.jujin.harness.app.backtest;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.dsl.MarketFactorDataProvider;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.run.DefaultFactorRunService;
import com.jujin.harness.factor.run.FactorRunRequest;
import com.jujin.harness.factor.run.FactorRunState;
import com.jujin.harness.factor.run.FactorRunStatus;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.FactorPanelRevision;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5c-4 多策略回测画像贯通 E2E：HTTP /api/backtest/multi 传 profileId/fingerprint/params，
 * 四策略结果落盘 profilePin、提交后改画像仍用提交时 pin、historical usage 每次策略一条。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class MultiBacktestProfileE2ETest {

    private static final int N = 25;
    private static final String REF = "custom:wf@1";
    private static final List<String> STRATEGIES = List.of("value", "momentum", "garp", "aigu");
    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY",
        "factor.panel.enabled", "factor.gc.draftDays", "factor.gc.validatedDays",
        "factor.gc.deprecatedDays", "factor.gc.retiredDays", "factor.gc.deletedDays");

    @TempDir
    Path dir;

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
        System.setProperty("factor.panel.enabled", "false");
        for (String k : List.of("factor.gc.draftDays", "factor.gc.validatedDays",
            "factor.gc.deprecatedDays", "factor.gc.retiredDays", "factor.gc.deletedDays")) {
            System.setProperty(k, "0");
        }
        return previous;
    }

    private static void restore(Map<String, String> previous) {
        for (var e : previous.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static HttpResponse<String> req(int port, String method, String path, String body)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (body != null) {
            builder.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HttpClient.newHttpClient().send(builder.build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path, String body) throws Exception {
        return req(port, "POST", path, body == null ? "" : body);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static FactorRunStatus awaitRun(DefaultFactorRunService svc, String runId) {
        long end = System.currentTimeMillis() + 60_000;
        FactorRunStatus last = null;
        while (System.currentTimeMillis() < end) {
            last = svc.status(runId);
            assertNotNull(last);
            if (last.state() == FactorRunState.COMPLETED || last.state() == FactorRunState.FAILED
                || last.state() == FactorRunState.CANCELLED) return last;
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); break;
            }
        }
        fail("factor_run 未在超时内结束: " + last);
        return last;
    }

    private static JsonObject awaitMulti(int port, String jobId) throws Exception {
        long end = System.currentTimeMillis() + 120_000;
        JsonObject last = null;
        while (System.currentTimeMillis() < end) {
            var resp = req(port, "GET", "/api/backtest/multi/" + jobId, null);
            assertEquals(200, resp.statusCode(), resp.body());
            last = JsonUtils.parseObject(resp.body());
            String status = last.getString("status");
            if ("completed".equals(status) || "failed".equals(status)) return last;
            Thread.sleep(50);
        }
        fail("多策略回测未在超时内结束: " + last);
        return last;
    }

    private static JsonObject awaitSingleJob(int port, String jobId) throws Exception {
        long end = System.currentTimeMillis() + 120_000;
        JsonObject last = null;
        while (System.currentTimeMillis() < end) {
            var resp = req(port, "GET", "/api/backtest/jobs/" + jobId, null);
            assertEquals(200, resp.statusCode(), resp.body());
            last = JsonUtils.parseObject(resp.body());
            String status = last.getString("status");
            if ("completed".equals(status) || "failed".equals(status)
                || "stopped".equals(status) || "cancelled".equals(status)) return last;
            Thread.sleep(50);
        }
        fail("单策略回测 job 未在超时内结束: " + last);
        return last;
    }

    private static void assertSpecPin(JsonObject pin, String fp, double customWeight,
                                      double momentumWeight) {
        assertNotNull(pin, "profilePin 缺失");
        assertEquals("mp", pin.getString("profileId"));
        assertEquals(fp, pin.getString("fingerprint"));
        assertEquals(3, pin.getObject("params").getObject(REF).getInt("w"));
        var weights = pin.getObject("weights");
        assertEquals(customWeight, weights.getDouble(REF), 1e-9);
        assertEquals(momentumWeight, weights.getDouble("momentum"), 1e-9);
        var refs = pin.getArray("refs");
        assertNotNull(refs);
        boolean found = false;
        for (Object o : refs.toList()) {
            if (o instanceof Map<?, ?> m && REF.equals(m.get("ref"))) {
                found = true;
                assertEquals(CustomFactorPanelStore.paramsHash(Map.of("w", 3)),
                    m.get("paramsHash"));
            }
        }
        assertTrue(found, "refs 缺 " + REF + ": " + refs);
    }

    private static void assertSamePin(JsonObject expected, JsonObject actual, String context) {
        assertNotNull(actual, context + " profilePin 缺失");
        assertEquals(expected.getString("profileId"), actual.getString("profileId"), context);
        assertEquals(expected.getString("fingerprint"), actual.getString("fingerprint"), context);
        assertEquals(3, actual.getObject("params").getObject(REF).getInt("w"), context);
        assertEquals(expected.getObject("weights").toMap(), actual.getObject("weights").toMap(),
            context + " weights 应保持提交时快照");
        var refs = actual.getArray("refs");
        assertNotNull(refs, context);
        boolean found = false;
        for (Object o : refs.toList()) {
            if (o instanceof Map<?, ?> m && REF.equals(m.get("ref"))) {
                found = true;
                assertEquals(CustomFactorPanelStore.paramsHash(Map.of("w", 3)),
                    m.get("paramsHash"), context);
                assertNotNull(m.get("sourceHash"));
                assertNotNull(m.get("dslVersion"));
                assertNotNull(m.get("fieldRegistry"));
                assertNotNull(m.get("status"));
            }
        }
        assertTrue(found, context + " refs 缺 " + REF + ": " + refs);
    }

    private static void assertSamePin(JsonObject expected, JsonObject actual) {
        assertSamePin(expected, actual, "profilePin");
    }

    @Test
    void multiBacktestProfilePinParamsSnapshotAndUsage() throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            List<LocalDate> dates = new ArrayList<>();
            LocalDate d = LocalDate.parse("2024-09-02");
            LocalDate maxDate = LocalDate.parse("2026-06-30");
            while (!d.isAfter(maxDate)) {
                if (TradingCalendar.isTradingDay(d, Market.CN)) dates.add(d);
                d = d.plusDays(1);
            }
            LocalDate startDate = dates.stream().filter(x -> !x.isBefore(LocalDate.parse("2026-03-02")))
                .findFirst().orElseThrow();
            int startIdx = dates.indexOf(startDate);
            LocalDate endDate = dates.get(startIdx + 14);
            assertFalse(startDate.minusDays(460).isBefore(dates.get(0)));

            Path cacheDir = DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            var stocks = new StringBuilder();
            for (int i = 0; i < N; i++) {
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
                var usedDates = dates.subList(0, dates.indexOf(endDate) + 1);
                for (int i = 0; i < N; i++) {
                    String c = code(i);
                    var bars = new ArrayList<KLineBar>();
                    var factors = new ArrayList<AdjustmentFactorStore.Factor>();
                    double close = 10.0 + i * 0.5;
                    for (int idx = 0; idx < usedDates.size(); idx++) {
                        LocalDate date = usedDates.get(idx);
                        if (idx > 0) close *= 1.0 + 0.001 + i * 0.0001;
                        BigDecimal p = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
                        long vol = 5_000_000L;
                        BigDecimal amount = p.multiply(BigDecimal.valueOf(vol))
                            .setScale(2, RoundingMode.HALF_UP);
                        bars.add(new KLineStore.Bar(date, p, p, p, p, vol, amount,
                            KLineStore.ADJUST_NONE));
                        factors.add(new AdjustmentFactorStore.Factor(date, BigDecimal.ONE));
                    }
                    kline.upsert(bars, c, Market.CN, KLineStore.Period.DAILY,
                        KLineStore.ADJUST_NONE);
                    factorStore.upsertFactors(c, Market.CN, factors);
                }
                for (String idxCode : List.of("SH000905", "SH000906")) {
                    var indexBars = new ArrayList<KLineBar>();
                    for (int idx = 0; idx < usedDates.size(); idx++) {
                        double close = 1000.0 * Math.pow(1.0015, idx);
                        BigDecimal p = BigDecimal.valueOf(close).setScale(4, RoundingMode.HALF_UP);
                        indexBars.add(new IndexKLineStore.Bar(usedDates.get(idx), p, p, p, p,
                            10_000_000L));
                    }
                    assertTrue(indexStore.upsert(idxCode, indexBars) > 0);
                }

                var registry = new FactorDslRegistry(DataLayout.factorsDir());
                var draft = registry.createDraft("wf", "wf", "",
                    "factor wf { params: { w: int = 3 [1, 10]; } "
                        + "value: ts_mean(return_1d, $w); normalize: rank; }",
                    List.of(), "e2e");
                assertTrue(draft.ok(), draft.code() + " " + draft.message());
                assertTrue(registry.markValidated("wf", 1, "e2e").ok());
                var panels = new CustomFactorPanelStore(
                    DataLayout.factorsDir().resolve("values/panels"), registry,
                    () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
                var index = new StockInfoIndex(null);
                var provider = new MarketFactorDataProvider(kline, fin, factorStore,
                    () -> index.allCnCodes());
                var runService = new DefaultFactorRunService(registry, provider,
                    DataLayout.factorsDir().resolve("values"), panels);
                String runId = runService.submit(new FactorRunRequest(REF,
                    startDate.toString(), endDate.toString(), "CN", Map.of("w", 3), List.of()));
                assertEquals(FactorRunState.COMPLETED, awaitRun(runService, runId).state());
                assertTrue(panels.has(panels.key(REF, Map.of("w", 3), "CN"),
                    startDate.toString()));
            } finally {
                db.close();
            }

            app = com.jujin.freeway.boot.FreewayApp.create(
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
                .autoDiscovery(false).start();
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var registry = app.get(FactorDslRegistry.class);

            var profile = new CustomScoringProfile("mp", "mp", Map.of(REF, 1.0));
            var pResp = post(port, "/api/factors/profiles",
                "{\"id\":\"mp\",\"name\":\"mp\",\"weights\":{\"custom:wf@1\":1.0}}");
            assertEquals(201, pResp.statusCode(), pResp.body());
            String fp = CustomScoringProfileStore.fingerprint(profile);

            String base = "/api/backtest/multi?strategies=value,momentum,garp,aigu"
                + "&start=" + startDate + "&end=" + endDate + "&capital=1000000";
            String paramsQ = "&params=" + enc("{\"w\":3}");

            // malformed JSON body / 数组 / null → 400，不创建 job、不登记 usage、不泄漏 pin。
            String withProfile = base + "&profileId=mp&profileFingerprint=" + enc(fp) + paramsQ;
            for (String badBody : List.of("{bad", "[]", "null")) {
                var bad = post(port, withProfile, badBody);
                assertEquals(400, bad.statusCode(), "malformed body " + badBody + " → " + bad.body());
                assertFalse(bad.body().contains("profilePin"), "400 响应不得泄漏 profilePin: " + bad.body());
            }
            var badNoProfile = post(port, base, "{bad");
            assertEquals(400, badNoProfile.statusCode(),
                "无 profile 默认请求 + 畸形 JSON body 也必须 400: " + badNoProfile.body());
            // P1-1: /api/backtest/multi 不支持 strategySpecId（query 与 JSON body 均 400，不建 job）。
            var specQuery = post(port, withProfile + "&strategySpecId=s1", "");
            assertEquals(400, specQuery.statusCode(),
                "multi query strategySpecId 应 400: " + specQuery.body());
            var specBody = post(port, base, "{\"strategySpecId\":\"s1\"}");
            assertEquals(400, specBody.statusCode(),
                "multi body strategySpecId 应 400: " + specBody.body());
            var specBodyWithProfile = post(port, base + "&profileId=mp&profileFingerprint="
                + enc(fp) + paramsQ, "{\"strategySpecId\":\"s1\"}");
            assertEquals(400, specBodyWithProfile.statusCode(),
                "multi query 画像 + body strategySpecId 应 400: " + specBodyWithProfile.body());
            var usageAfterMalformed = registry.usageReport("wf", 1);
            assertTrue(((List<?>) usageAfterMalformed.get("historical")).stream()
                    .noneMatch(o -> o instanceof Map<?, ?> m
                        && "backtest-run".equals(m.get("kind"))),
                "malformed JSON 请求不得登记 backtest usage: " + usageAfterMalformed.get("historical"));

            // 参数校验 400：缺 profileId / 未知 / 指纹不符 / 非法 JSON params。
            var noIdFp = post(port, base + "&profileFingerprint=" + enc(fp), "");
            assertEquals(400, noIdFp.statusCode(), noIdFp.body());
            var noIdParams = post(port, base + paramsQ, "");
            assertEquals(400, noIdParams.statusCode(), noIdParams.body());
            var unknown = post(port, base + "&profileId=missing&profileFingerprint="
                + enc(fp) + paramsQ, "");
            assertEquals(400, unknown.statusCode(), unknown.body());
            var badFp = post(port, base + "&profileId=mp&profileFingerprint=deadbeef" + paramsQ, "");
            assertEquals(400, badFp.statusCode(), badFp.body());
            var badParams = post(port, base + "&profileId=mp&profileFingerprint="
                + enc(fp) + "&params=" + enc("not-json"), "");
            assertEquals(400, badParams.statusCode(), badParams.body());

            Map<String, Object> usageBefore = registry.usageReport("wf", 1);
            List<?> histBefore = (List<?>) usageBefore.get("historical");
            assertTrue(histBefore.stream().noneMatch(o -> o instanceof Map<?, ?> m
                    && "backtest-run".equals(m.get("kind"))),
                "400 失败不得登记 backtest usage: " + histBefore);

            // 提交多策略（202），随后立即 PUT 改画像权重；job 必须保持提交时 pin。
            var submitResp = post(port, base + "&profileId=mp&profileFingerprint="
                + enc(fp) + paramsQ, "");
            assertEquals(202, submitResp.statusCode(), submitResp.body());
            var submitJob = JsonUtils.parseObject(submitResp.body());
            String jobId = submitJob.getString("id");
            assertNotNull(jobId);
            assertEquals("mp", submitJob.getString("profileId"), submitResp.body());
            assertEquals(fp, submitJob.getString("profileFingerprint"), submitResp.body());
            var submitPin = submitJob.getObject("profilePin");
            assertNotNull(submitPin, "多策略 job 顶层应含 profilePin: " + submitResp.body());
            assertSamePin(submitPin, submitPin);

            var newFp = CustomScoringProfileStore.fingerprint(
                new CustomScoringProfile("mp", "mp",
                    Map.of(REF, 0.5, "momentum", 0.5)));
            var putProfile = req(port, "PUT", "/api/factors/profiles/mp",
                "{\"name\":\"mp\",\"weights\":{\"custom:wf@1\":0.5,\"momentum\":0.5}}");
            assertEquals(200, putProfile.statusCode(), putProfile.body());
            assertNotEquals(fp, newFp);
            assertEquals(newFp, CustomScoringProfileStore.fingerprint(new CustomScoringProfile(
                "mp", "mp", Map.of(REF, 0.5, "momentum", 0.5))));

            var done = awaitMulti(port, jobId);
            assertEquals("completed", done.getString("status"),
                "多策略 job 应完成: " + done);
            var jobPin = done.getObject("profilePin");
            assertNotNull(jobPin);
            assertSamePin(submitPin, jobPin);
            var results = done.getArray("results");
            assertNotNull(results);
            assertEquals(STRATEGIES.size(), results.size(), JsonUtils.toJson(done));
            var seenStrategies = new LinkedHashSet<String>();
            var outputDir = DataLayout.outputsDir().resolve("backtest");
            for (Object o : results.toList()) {
                assertTrue(o instanceof Map<?, ?>, "result 项应为对象: " + o);
                Map<?, ?> r = (Map<?, ?>) o;
                String sid = String.valueOf(r.get("strategy"));
                seenStrategies.add(sid);
                String st = String.valueOf(r.get("status"));
                assertTrue("completed".equals(st) || "stopped".equals(st),
                    sid + " 状态应 completed/stopped: " + r);
                Object fileObj = r.get("resultFile");
                assertNotNull(fileObj, sid + " 应有 resultFile");
                Path persisted = Path.of(String.valueOf(fileObj));
                assertTrue(Files.isRegularFile(persisted), sid + " 结果文件不存在: " + persisted);
                var resultJson = JsonUtils.parseObject(Files.readString(persisted,
                    StandardCharsets.UTF_8));
                assertNotNull(resultJson);
                var resultPin = resultJson.getObject("profilePin");
                assertNotNull(resultPin, sid + " 结果 JSON 缺 profilePin");
                assertSamePin(submitPin, resultPin, sid + " result");
            }
            assertEquals(new LinkedHashSet<>(STRATEGIES), seenStrategies, JsonUtils.toJson(done));

            // 改画像后再查 job：仍是提交时 pin/fingerprint。
            var afterPutJob = awaitMulti(port, jobId);
            assertEquals(fp, afterPutJob.getString("profileFingerprint"));
            assertSamePin(submitPin, afterPutJob.getObject("profilePin"));

            // usage：每策略一条 backtest:<jobId>:<strategy>，无 active、无 sync 重复。
            Map<String, Object> usage = registry.usageReport("wf", 1);
            List<?> activeItems = (List<?>) usage.get("active");
            assertTrue(activeItems.stream().noneMatch(o -> o instanceof Map<?, ?> m
                    && "backtest-run".equals(m.get("kind"))),
                "multi 回测不得登记 active: " + activeItems);
            var histRefs = new ArrayList<String>();
            for (Object o : (List<?>) usage.get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) {
                    histRefs.add(String.valueOf(m.get("ref")));
                }
            }
            var expectedRefs = STRATEGIES.stream()
                .map(s -> "backtest:" + jobId + ":" + s).toList();
            assertEquals(expectedRefs.size(), histRefs.size(),
                "每策略应恰好一条 historical: " + histRefs);
            assertEquals(new LinkedHashSet<>(expectedRefs), new LinkedHashSet<>(histRefs),
                "multi historical refs 不符: " + histRefs);
            assertTrue(histRefs.stream().noneMatch(r -> r.contains("sync")),
                "不得有额外 sync 记录: " + histRefs);

            // 失败 job（start 早于复权覆盖 → 每策略 validateFactorCoverage 失败）：不登记任何 usage。
            var failSubmit = post(port, "/api/backtest/multi?strategies=momentum,value"
                + "&start=2000-01-01&end=2000-02-28&profileId=mp&profileFingerprint="
                + enc(newFp) + paramsQ, "");
            assertEquals(202, failSubmit.statusCode(), failSubmit.body());
            String failJobId = JsonUtils.parseObject(failSubmit.body()).getString("id");
            assertNotNull(failJobId);
            var failDone = awaitMulti(port, failJobId);
            assertEquals("failed", failDone.getString("status"), JsonUtils.toJson(failDone));
            var failResults = failDone.getArray("results");
            assertNotNull(failResults);
            assertEquals(2, failResults.size(), JsonUtils.toJson(failDone));
            for (Object o : failResults.toList()) {
                assertTrue(o instanceof Map<?, ?>);
                Map<?, ?> r = (Map<?, ?>) o;
                assertEquals("failed", String.valueOf(r.get("status")), String.valueOf(r));
                assertNotNull(r.get("error"), "失败策略应带 error: " + r);
            }
            var usageAfterFail = registry.usageReport("wf", 1);
            var failHist = new ArrayList<String>();
            for (Object o : (List<?>) usageAfterFail.get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) {
                    failHist.add(String.valueOf(m.get("ref")));
                }
            }
            assertEquals(new LinkedHashSet<>(expectedRefs), new LinkedHashSet<>(failHist),
                "失败策略不得登记 usage，既有成功记录保持不变: " + failHist);
            assertEquals(expectedRefs.size(), failHist.size(), "不得有重复/sync 记录: " + failHist);
            assertTrue(failHist.stream().noneMatch(r -> r.contains("sync")),
                "失败 job 不得产生 sync 记录: " + failHist);
            assertTrue(((List<?>) usageAfterFail.get("active")).stream()
                    .noneMatch(o -> o instanceof Map<?, ?> m
                        && "backtest-run".equals(m.get("kind"))),
                "失败 job 不得登记 active: " + usageAfterFail.get("active"));

            // E6：strategySpecId 单策略回测（run 同步 + jobs 异步），profilePin/usage 与普通画像一致。
            var createSpec = post(port, "/api/strategies",
                "{\"id\":\"sp1\",\"name\":\"sp1\",\"description\":\"e6\","
                    + "\"baseStrategy\":\"momentum\",\"profileId\":\"mp\","
                    + "\"params\":{\"w\":3},\"strategyParams\":{\"capital\":500000}}");
            assertEquals(201, createSpec.statusCode(), createSpec.body());
            // 直接 executePinned 不得绕过 strategySpecId（冲突覆盖 / 与 pinned 同传 / 未知 spec）。
            var jobsSvc = app.get(BacktestRunService.class);
            assertThrows(IllegalArgumentException.class, () -> jobsSvc.executePinned(
                Map.of("strategySpecId", "sp1", "strategy", "value",
                    "start", startDate.toString(), "end", endDate.toString()), null),
                "executePinned(strategySpecId, null) 不得绕过 spec 覆盖校验");
            assertThrows(IllegalArgumentException.class, () -> jobsSvc.executePinned(
                Map.of("strategySpecId", "missing",
                    "start", startDate.toString(), "end", endDate.toString()), null),
                "executePinned 未知 strategySpecId 应 IAE");
            assertThrows(IllegalArgumentException.class, () -> jobsSvc.executePinned(
                Map.of("strategySpecId", "sp1",
                    "start", startDate.toString(), "end", endDate.toString()),
                new BacktestRunService.PinnedProfile(
                    new CustomScoringProfile("mp", "mp", Map.of()), null, Map.of())),
                "executePinned 同时传 strategySpecId 与 pinned 应 IAE");
            var syncResp = post(port, "/api/backtest/run?strategySpecId=sp1&start="
                + startDate + "&end=" + endDate, "");
            assertEquals(200, syncResp.statusCode(), syncResp.body());
            var syncJson = JsonUtils.parseObject(syncResp.body());
            var syncResult = syncJson.getObject("result") != null
                ? syncJson.getObject("result") : syncJson;
            assertSpecPin(syncResult.getObject("profilePin"), newFp, 0.5, 0.5);

            var specJobResp = post(port, "/api/backtest/jobs",
                "{\"strategySpecId\":\"sp1\",\"start\":\"" + startDate
                    + "\",\"end\":\"" + endDate + "\"}");
            assertEquals(202, specJobResp.statusCode(), specJobResp.body());
            String specJobId = JsonUtils.parseObject(specJobResp.body()).getString("id");
            assertNotNull(specJobId);
            // 提交后立刻 PUT profile 改成另一组权重：job 必须仍用提交时 pin。
            var putAgain = req(port, "PUT", "/api/factors/profiles/mp",
                "{\"name\":\"mp\",\"weights\":{\"custom:wf@1\":0.7,\"momentum\":0.3}}");
            assertEquals(200, putAgain.statusCode(), putAgain.body());
            var specJobDone = awaitSingleJob(port, specJobId);
            assertEquals("completed", specJobDone.getString("status"), JsonUtils.toJson(specJobDone));
            var specJobResult = specJobDone.getObject("result");
            assertNotNull(specJobResult, JsonUtils.toJson(specJobDone));
            assertSpecPin(specJobResult.getObject("profilePin"), newFp, 0.5, 0.5);

            Map<String, Object> usageSpec = registry.usageReport("wf", 1);
            var specRefs = new ArrayList<String>();
            for (Object o : (List<?>) usageSpec.get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))
                    && String.valueOf(m.get("ref")).contains(specJobId)) {
                    specRefs.add(String.valueOf(m.get("ref")));
                }
            }
            assertEquals(List.of("backtest:" + specJobId), specRefs,
                "strategySpecId job 应只登记一条 backtest:<jobId>: " + specRefs);
            assertTrue(((List<?>) usageSpec.get("active")).stream().noneMatch(o ->
                    o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))),
                "strategySpecId job 不得登记 active: " + usageSpec.get("active"));

            // 工具 schema/描述 + 文档断言 + chat 89。
            var jobs = app.get(BacktestRunService.class);
            var ability = new com.jujin.harness.app.backtest.BacktestAbility(jobs, null, null, dir);
            var tool = ability.tools(com.jujin.harness.agent.ability.Ability.Bindings.NONE).stream()
                .filter(t -> t.name().equals("submit_backtest")).findFirst().orElseThrow();
            Object props = tool.inputSchemaMap().get("properties");
            assertTrue(props instanceof Map<?, ?>);
            var names = ((Map<?, ?>) props).keySet().stream().map(String::valueOf).toList();
            assertTrue(names.containsAll(List.of("profileId", "profileFingerprint", "params",
                    "strategySpecId")),
                "submit_backtest schema 缺画像/策略规格参数: " + names);
            assertTrue(tool.description().contains("画像")
                    || tool.description().contains("profile"),
                "submit_backtest 描述应说明画像参数: " + tool.description());
            assertTrue(tool.description().contains("strategySpecId")
                    || tool.description().contains("策略预设")
                    || tool.description().contains("策略规格")
                    || tool.description().contains("策略配置"),
                "submit_backtest 描述应说明 strategySpecId: " + tool.description());
            Path docs = Files.isRegularFile(Path.of("docs/ops-api.md"))
                ? Path.of("docs/ops-api.md") : Path.of("../docs/ops-api.md");
            assertTrue(Files.isRegularFile(docs), "找不到 docs/ops-api.md");
            String docText = Files.readString(docs, StandardCharsets.UTF_8);
            assertTrue(docText.contains("/api/backtest/multi")
                    && docText.contains("profileId")
                    && docText.contains("profileFingerprint")
                    && docText.contains("params"),
                "docs/ops-api.md 多策略接口应说明画像参数");
            var face = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                    com.jujin.harness.agent.ability.Ability.Bindings.of(Map.of(
                        "market", Market.CN, "account", "default", "userId", "e5c4-face")));
            assertEquals(89, face.tools().size(), "chat 工具面仍应 89");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
