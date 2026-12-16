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

    private static void assertProfilePinWithWeights(JsonObject pin, String fp,
                                                    double customWeight, double momentumWeight,
                                                    String context) {
        assertNotNull(pin, context + " profilePin 缺失");
        assertEquals("mp", pin.getString("profileId"), context);
        assertEquals(fp, pin.getString("fingerprint"), context);
        assertEquals(3, pin.getObject("params").getObject(REF).getInt("w"), context);
        var weights = pin.getObject("weights");
        assertEquals(customWeight, weights.getDouble(REF), 1e-9, context);
        assertEquals(momentumWeight, weights.getDouble("momentum"), 1e-9, context);
        var refs = pin.getArray("refs");
        assertNotNull(refs, context);
        boolean found = false;
        for (Object o : refs.toList()) {
            if (o instanceof Map<?, ?> m && REF.equals(m.get("ref"))) {
                found = true;
                assertEquals(CustomFactorPanelStore.paramsHash(Map.of("w", 3)),
                    m.get("paramsHash"), context);
            }
        }
        assertTrue(found, context + " refs 缺 " + REF + ": " + refs);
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

    private static JsonObject specBodyOf(String response) {
        var o = JsonUtils.parseObject(response);
        assertNotNull(o, "响应应为 JSON: " + response);
        var s = o.getObject("strategy");
        if (s == null) s = o.getObject("spec");
        return s != null ? s : o;
    }

    private static JsonObject jobProfilePin(Map<?, ?> result) {
        Object pin = result.get("profilePin");
        if (pin == null) return null;
        return JsonUtils.parseObject(JsonUtils.toJson(pin));
    }

    private static void assertFactorPinWithParams(JsonObject pin, String fp, double customWeight,
                                                 double momentumWeight, int w, String context) {
        assertNotNull(pin, context + " profilePin 缺失");
        assertEquals("mp", pin.getString("profileId"), context);
        assertEquals(fp, pin.getString("fingerprint"), context);
        assertEquals(w, pin.getObject("params").getObject(REF).getInt("w"), context);
        var weights = pin.getObject("weights");
        assertEquals(customWeight, weights.getDouble(REF), 1e-9, context);
        assertEquals(momentumWeight, weights.getDouble("momentum"), 1e-9, context);
        var refs = pin.getArray("refs");
        assertNotNull(refs, context);
        boolean found = false;
        for (Object o : refs.toList()) {
            if (o instanceof Map<?, ?> m && REF.equals(m.get("ref"))) {
                found = true;
                assertEquals(CustomFactorPanelStore.paramsHash(Map.of("w", w)),
                    m.get("paramsHash"), context);
            }
        }
        assertTrue(found, context + " refs 缺 " + REF + ": " + refs);
    }

    private static long countSyncRefs(FactorDslRegistry registry) {
        return ((List<?>) registry.usageReport("wf", 1).get("historical")).stream()
            .filter(o -> o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))
                && String.valueOf(m.get("ref")).startsWith("backtest:sync-"))
            .count();
    }

    private static List<String> multiJobRefs(FactorDslRegistry registry, String jobId) {
        var out = new ArrayList<String>();
        for (Object o : (List<?>) registry.usageReport("wf", 1).get("historical")) {
            if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) {
                String ref = String.valueOf(m.get("ref"));
                if (ref.contains(jobId)) out.add(ref);
            }
        }
        return out;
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
                for (int w : List.of(3, 4)) {
                    String runId = runService.submit(new FactorRunRequest(REF,
                        startDate.toString(), endDate.toString(), "CN", Map.of("w", w), List.of()));
                    assertEquals(FactorRunState.COMPLETED, awaitRun(runService, runId).state());
                    assertTrue(panels.has(panels.key(REF, Map.of("w", w), "CN"),
                        startDate.toString()), "panel w=" + w + " 应已生成");
                }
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
            var pubSp1 = post(port, "/api/strategies/sp1/publish", "{}");
            assertEquals(200, pubSp1.statusCode(), pubSp1.body());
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

            // ── E7：多策略回测支持 strategySpecIds（多 spec 各自 pin/usage/baseStrategy） ──
            // 当前 profile mp 为 E6 改后的 custom:wf@1=0.7 + momentum=0.3。
            String e7Fp = CustomScoringProfileStore.fingerprint(
                new CustomScoringProfile("mp", "mp", Map.of(REF, 0.7, "momentum", 0.3)));
            var e7CreateA = post(port, "/api/strategies",
                "{\"id\":\"e7a\",\"name\":\"e7a\",\"baseStrategy\":\"momentum\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":3},"
                    + "\"strategyParams\":{\"capital\":500000,\"warmupDays\":0}}");
            assertEquals(201, e7CreateA.statusCode(), e7CreateA.body());
            assertEquals(e7Fp, specBodyOf(e7CreateA.body()).getString("profileFingerprint"));
            var e7CreateB = post(port, "/api/strategies",
                "{\"id\":\"e7b\",\"name\":\"e7b\",\"baseStrategy\":\"value\","
                    + "\"strategyParams\":{\"capital\":300000,\"warmupDays\":0}}");
            assertEquals(201, e7CreateB.statusCode(), e7CreateB.body());
            assertEquals(200, post(port, "/api/strategies/e7a/publish", "{}").statusCode());
            assertEquals(200, post(port, "/api/strategies/e7b/publish", "{}").statusCode());

            int e7HistBefore = 0;
            for (Object o : (List<?>) registry.usageReport("wf", 1).get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) e7HistBefore++;
            }
            String e7Base = "/api/backtest/multi?start=" + startDate + "&end=" + endDate
                + "&capital=1000000";
            // 400 边界：与 strategies 同传 / 与单数 strategySpecId 同传 / 未知或不合法 spec /
            // 超过 8 个 / 受控键覆盖。
            for (String path : List.of(
                    e7Base + "&strategySpecIds=e7a,e7b&strategies=value,momentum",
                    e7Base + "&strategySpecIds=e7a&strategySpecId=sp1",
                    e7Base + "&strategySpecIds=e7a,missing",
                    e7Base + "&strategySpecIds=BAD",
                    e7Base + "&strategySpecIds=e7a,e7b,e7a,e7b,e7a,e7b,e7a,e7b,e7a",
                    e7Base + "&strategySpecIds=e7a&strategy=value",
                    e7Base + "&strategySpecIds=e7a&profileId=mp",
                    e7Base + "&strategySpecIds=e7a&profileFingerprint=" + enc(e7Fp),
                    e7Base + "&strategySpecIds=e7a&params=" + enc("{\"w\":4}"))) {
                var bad = post(port, path, "");
                assertEquals(400, bad.statusCode(), "E7 非法多策略请求应 400: " + path
                    + " -> " + bad.statusCode() + " " + bad.body());
            }
            var e7BodyControlled = post(port,
                e7Base + "&strategySpecIds=e7a", "{\"strategy\":\"value\"}");
            assertEquals(400, e7BodyControlled.statusCode(),
                "E7 body 受控键 strategy 应 400: " + e7BodyControlled.body());
            var e7BodyParams = post(port,
                e7Base + "&strategySpecIds=e7a", "{\"params\":{\"w\":4}}");
            assertEquals(400, e7BodyParams.statusCode(),
                "E7 body 受控键 params 应 400: " + e7BodyParams.body());
            int e7HistAfterBad = 0;
            for (Object o : (List<?>) registry.usageReport("wf", 1).get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) e7HistAfterBad++;
            }
            assertEquals(e7HistBefore, e7HistAfterBad, "E7 400 请求不得登记 usage");

            // 成功提交：两个不同 spec（e7a 带 profile+params；e7b built-in 无 profile），
            // 全局 overrides capital/warmupDays 覆盖 spec.strategyParams。
            long e7SyncBefore = ((List<?>) registry.usageReport("wf", 1).get("historical"))
                .stream().filter(o -> o instanceof Map<?, ?> m
                    && "backtest-run".equals(m.get("kind"))
                    && String.valueOf(m.get("ref")).startsWith("backtest:sync-"))
                .count();
            String e7SuccessBase = "/api/backtest/multi?start=" + startDate
                + "&end=" + endDate;
            var e7Submit = post(port, e7SuccessBase + "&strategySpecIds=" + enc("e7a,e7b")
                + "&capital=777777&warmupDays=10", "");
            assertEquals(202, e7Submit.statusCode(), e7Submit.body());
            var e7SubmitJob = JsonUtils.parseObject(e7Submit.body());
            String e7JobId = e7SubmitJob.getString("id");
            assertNotNull(e7JobId);
            // 提交后立刻修改 spec e7a（换 baseStrategy/params/strategyParams）与 profile mp 权重：
            // 已提交 job 必须保持提交时快照。
            var updE7a = req(port, "PUT", "/api/strategies/e7a",
                "{\"id\":\"e7a\",\"name\":\"e7a-changed\",\"baseStrategy\":\"garp\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":4},"
                    + "\"strategyParams\":{\"capital\":900000}}");
            assertEquals(200, updE7a.statusCode(), updE7a.body());
            var e7PutProfile = req(port, "PUT", "/api/factors/profiles/mp",
                "{\"name\":\"mp\",\"weights\":{\"custom:wf@1\":0.9,\"momentum\":0.1}}");
            assertEquals(200, e7PutProfile.statusCode(), e7PutProfile.body());

            var e7Done = awaitMulti(port, e7JobId);
            assertEquals("completed", e7Done.getString("status"), JsonUtils.toJson(e7Done));
            var e7IdsArr = e7Done.getArray("strategySpecIds");
            assertNotNull(e7IdsArr, "GET multi job 应返回 strategySpecIds: " + JsonUtils.toJson(e7Done));
            assertEquals(List.of("e7a", "e7b"),
                e7IdsArr.toList().stream().map(String::valueOf).toList(),
                "strategySpecIds 应保持提交列表");
            var e7Results = e7Done.getArray("results");
            assertNotNull(e7Results);
            assertEquals(2, e7Results.size(), JsonUtils.toJson(e7Done));
            Map<String, Map<?, ?>> bySpec = new LinkedHashMap<>();
            for (Object o : e7Results.toList()) {
                assertTrue(o instanceof Map<?, ?>, "result 项应为对象: " + o);
                Map<?, ?> r = (Map<?, ?>) o;
                String sid = String.valueOf(r.get("strategySpecId"));
                bySpec.put(sid, r);
            }
            assertEquals(Set.of("e7a", "e7b"), bySpec.keySet(), "结果应含两个 spec: " + bySpec.keySet());

            // e7a：momentum + profile（pin 为提交时 0.7/0.3）
            var rA = bySpec.get("e7a");
            assertEquals("e7a", String.valueOf(rA.get("strategy")),
                "E7 result.strategy 应为 specId: " + rA);
            assertEquals("momentum", String.valueOf(rA.get("baseStrategy")),
                "提交后 PUT spec 不得影响已提交 baseStrategy: " + rA);
            String stA = String.valueOf(rA.get("status"));
            assertTrue("completed".equals(stA) || "stopped".equals(stA), "e7a: " + rA);
            JsonObject pinA = jobProfilePin(rA);
            assertProfilePinWithWeights(pinA, e7Fp, 0.7, 0.3, "e7a job result");
            Path fileA = Path.of(String.valueOf(rA.get("resultFile")));
            assertTrue(Files.isRegularFile(fileA), "e7a resultFile 不存在: " + fileA);
            var fileJsonA = JsonUtils.parseObject(Files.readString(fileA, StandardCharsets.UTF_8));
            assertProfilePinWithWeights(fileJsonA.getObject("profilePin"), e7Fp, 0.7, 0.3,
                "e7a result file");
            var cfgA = fileJsonA.getObject("config");
            assertNotNull(cfgA, "result 应含 config");
            assertEquals(777777.0, cfgA.get("initialCapital") instanceof Number n
                ? n.doubleValue() : -1, 1e-6, "capital override 应覆盖 spec 默认: " + cfgA);
            assertEquals(10, cfgA.getInt("warmupDays"), "warmupDays override 应生效: " + cfgA);
            assertEquals(startDate.toString(), cfgA.getString("startDate"));
            assertEquals(endDate.toString(), cfgA.getString("endDate"));

            // e7b：built-in value，无 profile，无 pin
            var rB = bySpec.get("e7b");
            assertEquals("e7b", String.valueOf(rB.get("strategy")), "result.strategy=specId: " + rB);
            assertEquals("value", String.valueOf(rB.get("baseStrategy")), "e7b baseStrategy: " + rB);
            String stB = String.valueOf(rB.get("status"));
            assertTrue("completed".equals(stB) || "stopped".equals(stB), "e7b: " + rB);
            JsonObject pinB = jobProfilePin(rB);
            assertTrue(pinB == null, "无 profile spec 结果不应有 profilePin: " + rB);
            Path fileB = Path.of(String.valueOf(rB.get("resultFile")));
            assertTrue(Files.isRegularFile(fileB), "e7b resultFile 不存在: " + fileB);
            var fileJsonB = JsonUtils.parseObject(Files.readString(fileB, StandardCharsets.UTF_8));
            assertNull(fileJsonB.getObject("profilePin"),
                "无 profile spec 结果文件 profilePin 应为 null/省略: " + fileJsonB.keySet());
            var cfgB = fileJsonB.getObject("config");
            assertNotNull(cfgB);
            assertEquals(777777.0, cfgB.get("initialCapital") instanceof Number n
                ? n.doubleValue() : -1, 1e-6, "capital override 应覆盖 e7b 默认: " + cfgB);
            assertEquals(10, cfgB.getInt("warmupDays"), "warmupDays override: " + cfgB);

            // usage：e7a 恰好一条 backtest:<jobId>:e7a，无 active/sync；e7b 无 custom ref 不产生 wf 记录。
            Map<String, Object> usageAfterE7 = registry.usageReport("wf", 1);
            var e7JobRefs = new ArrayList<String>();
            var e7AllRefs = new ArrayList<String>();
            for (Object o : (List<?>) usageAfterE7.get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) {
                    String ref = String.valueOf(m.get("ref"));
                    e7AllRefs.add(ref);
                    if (ref.contains(e7JobId)) e7JobRefs.add(ref);
                }
            }
            assertEquals(List.of("backtest:" + e7JobId + ":e7a"), e7JobRefs,
                "E7 成功策略应各登记一条 backtest:<jobId>:<specId>: " + e7JobRefs);
            assertTrue(e7JobRefs.stream().noneMatch(r -> r.contains("sync")),
                "E7 job 不得有 sync 重复: " + e7JobRefs);
            long e7SyncAfter = e7AllRefs.stream()
                .filter(r -> r.startsWith("backtest:sync-")).count();
            assertEquals(e7SyncBefore, e7SyncAfter,
                "E7 成功 job 不得新增 sync 记录: " + e7AllRefs);
            assertTrue(((List<?>) usageAfterE7.get("active")).stream().noneMatch(o ->
                    o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))),
                "E7 不得登记 active: " + usageAfterE7.get("active"));

            // 失败 E7 job（start 早于因子覆盖 → 各策略失败）：不登记任何 usage。
            // profile 已被改，先刷新 e7a 的 profileFingerprint 以便通过 submit 校验。
            var refreshA = req(port, "PUT", "/api/strategies/e7a",
                "{\"id\":\"e7a\",\"name\":\"e7a\",\"baseStrategy\":\"momentum\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":3}}");
            assertEquals(200, refreshA.statusCode(), refreshA.body());
            // E8：update published 产生新 draft（v2），需发布后才能回测。
            var publishA2 = post(port, "/api/strategies/e7a/publish", "{}");
            assertEquals(200, publishA2.statusCode(), publishA2.body());
            var e7FailResp = post(port, "/api/backtest/multi?strategySpecIds=" + enc("e7a,e7b")
                + "&start=2000-01-01&end=2000-02-28", "");
            assertEquals(202, e7FailResp.statusCode(), e7FailResp.body());
            String e7FailId = JsonUtils.parseObject(e7FailResp.body()).getString("id");
            assertNotNull(e7FailId);
            var e7FailDone = awaitMulti(port, e7FailId);
            assertEquals("failed", e7FailDone.getString("status"), JsonUtils.toJson(e7FailDone));
            var e7FailResults = e7FailDone.getArray("results");
            assertNotNull(e7FailResults);
            assertEquals(2, e7FailResults.size(), JsonUtils.toJson(e7FailDone));
            for (Object o : e7FailResults.toList()) {
                assertTrue(o instanceof Map<?, ?>);
                Map<?, ?> r = (Map<?, ?>) o;
                assertEquals("failed", String.valueOf(r.get("status")), String.valueOf(r));
                assertNotNull(r.get("strategySpecId"), "失败结果也应带 strategySpecId: " + r);
            }
            Map<String, Object> usageAfterE7Fail = registry.usageReport("wf", 1);
            long e7FailSync = 0;
            for (Object o : (List<?>) usageAfterE7Fail.get("historical")) {
                if (o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))) {
                    String ref = String.valueOf(m.get("ref"));
                    assertFalse(ref.contains(e7FailId), "失败策略不得登记 usage: " + ref);
                    if (ref.startsWith("backtest:sync-")) e7FailSync++;
                }
            }
            assertEquals(e7SyncBefore, e7FailSync,
                "失败 E7 job 不得新增 sync 记录: " + usageAfterE7Fail.get("historical"));
            assertTrue(((List<?>) usageAfterE7Fail.get("active")).stream().noneMatch(o ->
                    o instanceof Map<?, ?> m && "backtest-run".equals(m.get("kind"))),
                "失败 E7 job 不得登记 active: " + usageAfterE7Fail.get("active"));

            // ── E7 复审 P1：同 profile 不同 params 不得共享顶层 pin ──
            String p1Fp = CustomScoringProfileStore.fingerprint(
                new CustomScoringProfile("mp", "mp", Map.of(REF, 0.9, "momentum", 0.1)));
            var spaCreate = post(port, "/api/strategies",
                "{\"id\":\"spa\",\"name\":\"spa\",\"baseStrategy\":\"momentum\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":3},"
                    + "\"strategyParams\":{\"capital\":500000}}");
            assertEquals(201, spaCreate.statusCode(), spaCreate.body());
            var spbCreate = post(port, "/api/strategies",
                "{\"id\":\"spb\",\"name\":\"spb\",\"baseStrategy\":\"momentum\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":4},"
                    + "\"strategyParams\":{\"capital\":500000}}");
            assertEquals(201, spbCreate.statusCode(), spbCreate.body());
            assertEquals(200, post(port, "/api/strategies/spa/publish", "{}").statusCode());
            assertEquals(200, post(port, "/api/strategies/spb/publish", "{}").statusCode());
            assertEquals(p1Fp, specBodyOf(spaCreate.body()).getString("profileFingerprint"));
            assertEquals(p1Fp, specBodyOf(spbCreate.body()).getString("profileFingerprint"));

            long syncBeforeP1 = countSyncRefs(registry);
            String p1Base = "/api/backtest/multi?start=" + startDate + "&end=" + endDate;
            var p1Submit = post(port, p1Base + "&strategySpecIds=" + enc("spa,spb")
                + "&capital=1000000", "");
            assertEquals(202, p1Submit.statusCode(), p1Submit.body());
            String p1JobId = JsonUtils.parseObject(p1Submit.body()).getString("id");
            assertNotNull(p1JobId);
            var p1Done = awaitMulti(port, p1JobId);
            Thread.sleep(100);
            assertEquals("completed", p1Done.getString("status"), JsonUtils.toJson(p1Done));
            assertNull(p1Done.getObject("profilePin"),
                "同 profile 不同 params 的 spec 不得共享顶层 profilePin: "
                    + JsonUtils.toJson(p1Done).substring(0,
                        Math.min(500, JsonUtils.toJson(p1Done).length())));
            var p1Results = p1Done.getArray("results");
            assertEquals(2, p1Results.size(), JsonUtils.toJson(p1Done));
            Map<String, Map<?, ?>> p1BySpec = new LinkedHashMap<>();
            for (Object o : p1Results.toList()) {
                assertTrue(o instanceof Map<?, ?>);
                Map<?, ?> r = (Map<?, ?>) o;
                p1BySpec.put(String.valueOf(r.get("strategySpecId")), r);
            }
            assertEquals(Set.of("spa", "spb"), p1BySpec.keySet(), JsonUtils.toJson(p1Done));
            JsonObject pinW3 = jobProfilePin(p1BySpec.get("spa"));
            JsonObject pinW4 = jobProfilePin(p1BySpec.get("spb"));
            assertFactorPinWithParams(pinW3, p1Fp, 0.9, 0.1, 3, "spa result");
            assertFactorPinWithParams(pinW4, p1Fp, 0.9, 0.1, 4, "spb result");
            assertNotEquals(pinW3.getObject("params").getObject(REF).getInt("w"),
                pinW4.getObject("params").getObject(REF).getInt("w"),
                "spa/spb pin params 应不同");
            for (var e : p1BySpec.entrySet()) {
                Map<?, ?> r = e.getValue();
                String st = String.valueOf(r.get("status"));
                assertTrue("completed".equals(st) || "stopped".equals(st), e.getKey() + ": " + r);
                var fileObj = r.get("resultFile");
                assertNotNull(fileObj, e.getKey() + " resultFile 缺失");
                Path persisted = Path.of(String.valueOf(fileObj));
                assertTrue(Files.isRegularFile(persisted), "结果文件不存在: " + persisted);
                var fileJson = JsonUtils.parseObject(Files.readString(persisted,
                    StandardCharsets.UTF_8));
                if ("spa".equals(e.getKey())) {
                    assertFactorPinWithParams(fileJson.getObject("profilePin"), p1Fp,
                        0.9, 0.1, 3, "spa result file");
                } else {
                    assertFactorPinWithParams(fileJson.getObject("profilePin"), p1Fp,
                        0.9, 0.1, 4, "spb result file");
                }
            }
            var p1Refs = multiJobRefs(registry, p1JobId);
            assertEquals(new LinkedHashSet<>(List.of("backtest:" + p1JobId + ":spa",
                    "backtest:" + p1JobId + ":spb")), new LinkedHashSet<>(p1Refs),
                "spa/spb 各登记一条 historical: " + p1Refs);
            assertEquals(2, p1Refs.size(), "不得重复/sync: " + p1Refs);
            assertTrue(p1Refs.stream().noneMatch(r -> r.contains("sync")), p1Refs.toString());
            assertEquals(syncBeforeP1, countSyncRefs(registry), "P1 job 不得新增 sync");
            assertTrue(((List<?>) registry.usageReport("wf", 1).get("active")).stream()
                    .noneMatch(o -> o instanceof Map<?, ?> m
                        && "backtest-run".equals(m.get("kind"))),
                "P1 job 不得 active");

            // ── E7 复审 P1：JSON body 数组/逗号字符串 + 严格空段 + 重复 query/去重 ──
            for (String badIds : List.of("e7a,,e7b", "e7a,", ",e7a")) {
                var badEmpty = post(port, p1Base + "&strategySpecIds=" + enc(badIds), "");
                assertEquals(400, badEmpty.statusCode(),
                    "strategySpecIds 空段应 400: " + badIds + " -> " + badEmpty.body());
            }
            var bodyArr = post(port, "/api/backtest/multi", "{\"strategySpecIds\":[\"e7a\",\"e7b\"],"
                + "\"start\":\"" + startDate + "\",\"end\":\"" + endDate + "\"}");
            assertEquals(202, bodyArr.statusCode(), bodyArr.body());
            var bodyArrJob = JsonUtils.parseObject(bodyArr.body());
            assertEquals(List.of("e7a", "e7b"),
                bodyArrJob.getArray("strategySpecIds").toList().stream().map(String::valueOf).toList(),
                bodyArr.body());
            var bodyArrDone = awaitMulti(port, bodyArrJob.getString("id"));
            Thread.sleep(100);
            assertEquals("completed", bodyArrDone.getString("status"), JsonUtils.toJson(bodyArrDone));
            assertEquals(2, bodyArrDone.getArray("results").size(), JsonUtils.toJson(bodyArrDone));

            var bodyCsv = post(port, "/api/backtest/multi", "{\"strategySpecIds\":\"e7a,e7b\","
                + "\"start\":\"" + startDate + "\",\"end\":\"" + endDate + "\"}");
            assertEquals(202, bodyCsv.statusCode(), bodyCsv.body());
            var bodyCsvJob = JsonUtils.parseObject(bodyCsv.body());
            assertEquals(List.of("e7a", "e7b"),
                bodyCsvJob.getArray("strategySpecIds").toList().stream().map(String::valueOf).toList(),
                bodyCsv.body());
            var bodyCsvDone = awaitMulti(port, bodyCsvJob.getString("id"));
            Thread.sleep(100);
            assertEquals("completed", bodyCsvDone.getString("status"), JsonUtils.toJson(bodyCsvDone));
            assertEquals(2, bodyCsvDone.getArray("results").size(), JsonUtils.toJson(bodyCsvDone));

            // 重复 specId 去重 + 重复 query capital 取最后一个。
            var dupSubmit = post(port, p1Base
                + "&strategySpecIds=e7b,e7b,e7b&capital=111111&capital=222222", "");
            assertEquals(202, dupSubmit.statusCode(), dupSubmit.body());
            var dupJob = JsonUtils.parseObject(dupSubmit.body());
            assertEquals(List.of("e7b"),
                dupJob.getArray("strategySpecIds").toList().stream().map(String::valueOf).toList(),
                dupSubmit.body());
            assertEquals(222222.0, ((Number) dupJob.toMap().get("capital")).doubleValue(), 1e-6,
                "重复 query capital 应取最后一个: " + dupSubmit.body());
            var dupDone = awaitMulti(port, dupJob.getString("id"));
            Thread.sleep(100);
            assertEquals("completed", dupDone.getString("status"), JsonUtils.toJson(dupDone));
            var dupResults = dupDone.getArray("results");
            assertEquals(1, dupResults.size(), JsonUtils.toJson(dupDone));
            Object dupR = dupResults.toList().get(0);
            assertTrue(dupR instanceof Map<?, ?>);
            Path dupFile = Path.of(String.valueOf(((Map<?, ?>) dupR).get("resultFile")));
            var dupFileJson = JsonUtils.parseObject(Files.readString(dupFile, StandardCharsets.UTF_8));
            assertEquals(222222.0, ((Number) dupFileJson.getObject("config").toMap()
                .get("initialCapital")).doubleValue(), 1e-6,
                "capital 覆盖应取最后一个 query 值");

            // ── E8：版本化 StrategySpec 的 PUBLISHED 解析与 id@N 回测 ──
            var e8Create = post(port, "/api/strategies",
                "{\"id\":\"e8v\",\"name\":\"e8v\",\"baseStrategy\":\"momentum\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":3},"
                    + "\"strategyParams\":{\"capital\":500000}}");
            assertEquals(201, e8Create.statusCode(), e8Create.body());
            assertEquals(p1Fp, specBodyOf(e8Create.body()).getString("profileFingerprint"));
            assertEquals(1, ((Number) specBodyOf(e8Create.body()).toMap().get("version")).intValue());
            assertEquals("draft", specBodyOf(e8Create.body()).getString("status"));
            // 未 publish → 回测 400。
            var e8StartEnd = "&start=" + startDate + "&end=" + endDate;
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=e8v" + e8StartEnd, "")
                .statusCode(), "DRAFT spec 不得回测");
            assertEquals(200, post(port, "/api/strategies/e8v/publish?version=1", "{}").statusCode());

            var e8Sync1 = post(port, "/api/backtest/run?strategySpecId=e8v" + e8StartEnd, "");
            assertEquals(200, e8Sync1.statusCode(), e8Sync1.body());
            var e8Sync1Json = JsonUtils.parseObject(e8Sync1.body());
            var e8Sync1Result = e8Sync1Json.getObject("result") != null
                ? e8Sync1Json.getObject("result") : e8Sync1Json;
            assertFactorPinWithParams(e8Sync1Result.getObject("profilePin"), p1Fp,
                0.9, 0.1, 3, "E8 sync v1");

            // PUT published → 新 DRAFT v2（value）；默认仍解析最新 PUBLISHED v1，@2 draft 拒绝。
            var e8Put = req(port, "PUT", "/api/strategies/e8v",
                "{\"id\":\"e8v\",\"name\":\"e8v2\",\"baseStrategy\":\"value\","
                    + "\"profileId\":\"mp\",\"params\":{\"w\":3},"
                    + "\"strategyParams\":{\"capital\":600000}}");
            assertEquals(200, e8Put.statusCode(), e8Put.body());
            assertEquals(2, ((Number) specBodyOf(e8Put.body()).toMap().get("version")).intValue());
            assertEquals("draft", specBodyOf(e8Put.body()).getString("status"));
            assertEquals("published", specBodyOf(req(port, "GET", "/api/strategies/e8v?version=1", null).body())
                .getString("status"));
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=e8v@2" + e8StartEnd, "")
                .statusCode(), "draft v2 不得回测");
            assertEquals(400, post(port, "/api/backtest/multi?strategySpecIds=e8v@2" + e8StartEnd, "")
                .statusCode(), "multi draft v2 不得回测");

            // publish v2 → v1 DEPRECATED，id@1 拒绝，id@2 成功（baseStrategy value）。
            var e8Pub2 = post(port, "/api/strategies/e8v/publish", "{}");
            assertEquals(200, e8Pub2.statusCode(), e8Pub2.body());
            assertEquals("deprecated", specBodyOf(req(port, "GET", "/api/strategies/e8v?version=1", null).body())
                .getString("status"));
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=e8v@1" + e8StartEnd, "")
                .statusCode(), "DEPRECATED v1 不得回测");
            assertEquals(400, post(port, "/api/backtest/multi?strategySpecIds=e8v@1" + e8StartEnd, "")
                .statusCode(), "multi DEPRECATED v1 不得回测");
            var e8Sync2 = post(port, "/api/backtest/run?strategySpecId=e8v@2" + e8StartEnd, "");
            assertEquals(200, e8Sync2.statusCode(), e8Sync2.body());
            var e8Sync2Json = JsonUtils.parseObject(e8Sync2.body());
            var e8Sync2Result = e8Sync2Json.getObject("result") != null
                ? e8Sync2Json.getObject("result") : e8Sync2Json;
            assertFactorPinWithParams(e8Sync2Result.getObject("profilePin"), p1Fp,
                0.9, 0.1, 3, "E8 sync v2");
            assertEquals(600000.0, e8Sync2Result.getObject("config").get("initialCapital") instanceof Number n
                ? n.doubleValue() : -1, 1e-6, "v2 strategyParams.capital 应生效");

            // multi strategySpecIds=e8v@2：保留原 ref，结果 pin/usage 语义不变。
            long e8SyncBefore = countSyncRefs(registry);
            var e8MultiResp = post(port, "/api/backtest/multi?strategySpecIds="
                + enc("e8v@2") + e8StartEnd, "");
            assertEquals(202, e8MultiResp.statusCode(), e8MultiResp.body());
            var e8MultiJob = JsonUtils.parseObject(e8MultiResp.body());
            String e8MultiId = e8MultiJob.getString("id");
            assertNotNull(e8MultiId);
            var e8MultiDone = awaitMulti(port, e8MultiId);
            Thread.sleep(100);
            assertEquals("completed", e8MultiDone.getString("status"), JsonUtils.toJson(e8MultiDone));
            assertEquals(List.of("e8v@2"), e8MultiDone.getArray("strategySpecIds")
                .toList().stream().map(String::valueOf).toList(), "job 应保留原 ref");
            var e8Results = e8MultiDone.getArray("results");
            assertEquals(1, e8Results.size(), JsonUtils.toJson(e8MultiDone));
            assertTrue(e8Results.toList().get(0) instanceof Map<?, ?>);
            Map<?, ?> e8R = (Map<?, ?>) e8Results.toList().get(0);
            assertEquals("e8v@2", String.valueOf(e8R.get("strategySpecId")),
                "结果 strategySpecId 应保留原 ref: " + e8R);
            assertEquals("value", String.valueOf(e8R.get("baseStrategy")), "v2 baseStrategy: " + e8R);
            String e8St = String.valueOf(e8R.get("status"));
            assertTrue("completed".equals(e8St) || "stopped".equals(e8St), "E8 multi: " + e8R);
            JsonObject e8Pin = jobProfilePin(e8R);
            assertFactorPinWithParams(e8Pin, p1Fp, 0.9, 0.1, 3, "E8 multi result");
            Path e8File = Path.of(String.valueOf(e8R.get("resultFile")));
            assertTrue(Files.isRegularFile(e8File), "E8 resultFile 不存在: " + e8File);
            var e8FileJson = JsonUtils.parseObject(Files.readString(e8File, StandardCharsets.UTF_8));
            assertFactorPinWithParams(e8FileJson.getObject("profilePin"), p1Fp,
                0.9, 0.1, 3, "E8 multi result file");
            var e8Refs = multiJobRefs(registry, e8MultiId);
            assertEquals(List.of("backtest:" + e8MultiId + ":e8v@2"), e8Refs,
                "E8 multi usage 应保留原 ref: " + e8Refs);
            assertEquals(e8SyncBefore, countSyncRefs(registry), "E8 multi 不得新增 sync");
            assertTrue(((List<?>) registry.usageReport("wf", 1).get("active")).stream()
                    .noneMatch(o -> o instanceof Map<?, ?> m
                        && "backtest-run".equals(m.get("kind"))),
                "E8 multi 不得 active");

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
