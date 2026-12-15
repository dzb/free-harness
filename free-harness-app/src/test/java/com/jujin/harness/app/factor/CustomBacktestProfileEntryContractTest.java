package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E5b-2 自定义画像回测入口契约：profile fingerprint、参数校验、工具 schema。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class CustomBacktestProfileEntryContractTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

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

    private static com.jujin.freeway.boot.AppRuntime startApp(Path dir) throws Exception {
        Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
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

    private static HttpResponse<String> put(int port, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static String stripQuery(String path) {
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    private static String errorText(int status, String body) {
        String text = body;
        try {
            var o = JsonUtils.parseObject(body);
            if (o != null && o.getString("error") != null) text = o.getString("error");
        } catch (RuntimeException ignored) { }
        return status + " " + text;
    }

    private static String storeFingerprint(CustomScoringProfile p) throws Exception {
        try {
            var m = CustomScoringProfileStore.class.getMethod("fingerprint",
                CustomScoringProfile.class);
            return (String) m.invoke(null, p);
        } catch (NoSuchMethodException e) {
            fail("CustomScoringProfileStore.fingerprint 未实现");
            return null;
        }
    }

    @Test
    void profileGetExposesFingerprint(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var created = post(port, "/api/factors/profiles",
                "{\"id\":\"fp1\",\"name\":\"指纹\",\"weights\":{\"momentum\":1.0}}");
            assertEquals(201, created.statusCode(), created.body());
            String expected = storeFingerprint(new CustomScoringProfile("fp1", "指纹",
                Map.of("momentum", 1.0)));
            assertEquals(expected, JsonUtils.parseObject(created.body()).getString("fingerprint"),
                "POST profile 响应含同级 fingerprint");

            var get = get(port, "/api/factors/profiles/fp1");
            assertEquals(200, get.statusCode(), get.body());
            var body = JsonUtils.parseObject(get.body());
            String fingerprint = body.getString("fingerprint");
            assertNotNull(fingerprint, "GET profile 响应必须含同级 fingerprint: " + get.body());
            assertTrue(fingerprint.matches("[0-9a-f]{64}"),
                "fingerprint 应为 64 位小写 hex: " + fingerprint);
            assertEquals(expected, fingerprint,
                "fingerprint 必须等于 CustomScoringProfileStore.fingerprint(profile)");

            var updated = put(port, "/api/factors/profiles/fp1",
                "{\"name\":\"指纹2\",\"weights\":{\"momentum\":0.5}}");
            assertEquals(200, updated.statusCode(), updated.body());
            String expectedUpdated = storeFingerprint(new CustomScoringProfile("fp1", "指纹2",
                Map.of("momentum", 0.5)));
            assertNotEquals(expected, expectedUpdated);
            assertEquals(expectedUpdated,
                JsonUtils.parseObject(updated.body()).getString("fingerprint"),
                "PUT profile 响应 fingerprint 跟随新权重");
            assertEquals(expectedUpdated,
                JsonUtils.parseObject(get(port, "/api/factors/profiles/fp1").body())
                    .getString("fingerprint"));
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void backtestRunUnknownProfileReturns400AndReleasesGuard(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            String query = "?profileId=missing-profile&strategy=momentum"
                + "&start=2026-01-01&end=2026-02-01";
            var first = post(port, "/api/backtest/run" + query, "");
            var firstErr = errorText(first.statusCode(), first.body());
            assertEquals(400, first.statusCode(), "未知画像应 400 而非 500: " + firstErr);
            assertTrue(firstErr.contains("画像") || firstErr.contains("不存在")
                    || firstErr.contains("profileId"),
                "error 应含画像/不存在/id 线索: " + firstErr);

            var second = post(port, "/api/backtest/run" + query, "");
            assertNotEquals(409, second.statusCode(),
                "首次校验失败后 BacktestGuard 必须释放，不得卡 409: " + second.body());
            assertEquals(400, second.statusCode(), second.body());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void backtestJobsValidatesProfileBeforeCreatingJob(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            assertEquals(201, post(port, "/api/factors/profiles",
                "{\"id\":\"p1\",\"name\":\"p1\",\"weights\":{\"momentum\":1.0}}").statusCode());
            int before = jobCount(port);

            var unknown = post(port, "/api/backtest/jobs",
                "{\"profileId\":\"missing\",\"strategy\":\"momentum\","
                    + "\"start\":\"2026-01-01\",\"end\":\"2026-02-01\"}");
            assertEquals(400, unknown.statusCode(),
                "jobs 未知 profileId 应同步 400: " + unknown.body());
            assertFalse(unknown.body().contains("jobId"), "不得创建 job: " + unknown.body());

            var mismatch = post(port, "/api/backtest/jobs",
                "{\"profileId\":\"p1\",\"profileFingerprint\":\"not-the-fingerprint\","
                    + "\"strategy\":\"momentum\",\"start\":\"2026-01-01\","
                    + "\"end\":\"2026-02-01\"}");
            assertEquals(400, mismatch.statusCode(),
                "profileFingerprint 不匹配应同步 400: " + mismatch.body());

            var fpNoProfile = post(port, "/api/backtest/jobs",
                "{\"profileFingerprint\":\"deadbeef\",\"strategy\":\"momentum\","
                    + "\"start\":\"2026-01-01\",\"end\":\"2026-02-01\"}");
            assertEquals(400, fpNoProfile.statusCode(),
                "profileFingerprint 无 profileId 应 400: " + fpNoProfile.body());

            assertEquals(before, jobCount(port), "失败请求不得创建 job");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    private static int jobCount(int port) throws Exception {
        var resp = get(port, "/api/backtest/jobs");
        assertEquals(200, resp.statusCode(), resp.body());
        var o = JsonUtils.parseObject(resp.body());
        return o.getArray("jobs") == null ? 0 : o.getArray("jobs").size();
    }

    @Test
    void unrunmutableRefsFailBeforeFactorCoverage(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            var reg = new FactorDslRegistry(com.jujin.harness.kernel.DataLayout.factorsDir());
            assertTrue(reg.createDraft("fa", "fa", "", "factor fa { value: close; }",
                List.of(), "u").ok());
            assertTrue(reg.markValidated("fa", 1, "v").ok());
            assertTrue(reg.createDraft("fd", "fd", "", "factor fd { value: close; }",
                List.of(), "u").ok());   // 保持 DRAFT

            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            // 直接构造无 registry 的旧式 store 落盘（模拟历史画像含不可运行引用）。
            var seedStore = new com.jujin.harness.factor.score.CustomScoringProfileStore(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("profiles"));
            seedStore.create(new com.jujin.harness.factor.score.CustomScoringProfile(
                "missingver", "mv", Map.of("custom:fa@2", 1.0)));
            seedStore.create(new com.jujin.harness.factor.score.CustomScoringProfile(
                "draftref", "dr", Map.of("custom:fd@1", 1.0)));

            for (String profile : List.of("missingver", "draftref")) {
                String ref = profile.equals("missingver") ? "custom:fa@2" : "custom:fd@1";
                String query = "?profileId=" + profile + "&strategy=momentum"
                    + "&start=2026-01-01&end=2026-02-01";
                var run = post(port, "/api/backtest/run" + query, "");
                String runErr = errorText(run.statusCode(), run.body());
                assertEquals(400, run.statusCode(),
                    "run 不可运行因子引用应 400: " + runErr);
                assertTrue(runErr.contains(ref), "error 应含 ref " + ref + ": " + runErr);
                assertFalse(runErr.contains("复权因子"),
                    "必须早于复权因子覆盖校验失败: " + runErr);

                var job = post(port, "/api/backtest/jobs",
                    "{\"profileId\":\"" + profile + "\",\"strategy\":\"momentum\","
                        + "\"start\":\"2026-01-01\",\"end\":\"2026-02-01\"}");
                String jobErr = errorText(job.statusCode(), job.body());
                assertEquals(400, job.statusCode(),
                    "jobs 不可运行因子引用应 400: " + jobErr);
                assertTrue(jobErr.contains(ref), "error 应含 ref " + ref + ": " + jobErr);
                assertFalse(jobErr.contains("复权因子"),
                    "必须早于复权因子覆盖校验失败: " + jobErr);
            }
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void backtestEntriesValidateParamsQueryAndBody(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            var reg = new FactorDslRegistry(com.jujin.harness.kernel.DataLayout.factorsDir());
            assertTrue(reg.createDraft("fa", "fa", "", "factor fa { value: close; }",
                List.of(), "u").ok());
            assertTrue(reg.markValidated("fa", 1, "v").ok());

            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var seedStore = new com.jujin.harness.factor.score.CustomScoringProfileStore(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("profiles"));
            seedStore.create(new com.jujin.harness.factor.score.CustomScoringProfile(
                "missingver", "mv", Map.of("custom:fa@2", 1.0)));
            int jobsBefore = jobCount(port);

            String baseRun = "/api/backtest/run?profileId=missingver&strategy=momentum"
                + "&start=2026-01-01&end=2026-02-01";
            var badRun = post(port, baseRun + "&params=not-json", "");
            assertEquals(400, badRun.statusCode(), badRun.body());
            assertTrue(errorText(badRun.statusCode(), badRun.body()).contains("params"),
                "query 非对象 params 应 400 提示 params: " + badRun.body());

            var arrayRun = post(port, baseRun + "&params=%5B1%2C2%5D", "");
            assertEquals(400, arrayRun.statusCode(), arrayRun.body());
            assertTrue(errorText(arrayRun.statusCode(), arrayRun.body()).contains("params"),
                "query JSON 数组 params 应 400 提示 params: " + arrayRun.body());

            var goodRun = post(port, baseRun + "&params=%7B%22w%22%3A10%7D", "");
            String goodRunErr = errorText(goodRun.statusCode(), goodRun.body());
            assertEquals(400, goodRun.statusCode(), goodRun.body());
            assertTrue(goodRunErr.contains("custom:fa@2"),
                "合法 params 应通过解析并进入后续画像 ref 校验: " + goodRunErr);

            String jobsBase = "\"profileId\":\"missingver\",\"strategy\":\"momentum\","
                + "\"start\":\"2026-01-01\",\"end\":\"2026-02-01\"";
            var badString = post(port, "/api/backtest/jobs",
                "{" + jobsBase + ",\"params\":\"not-json\"}");
            assertEquals(400, badString.statusCode(), badString.body());
            assertTrue(errorText(badString.statusCode(), badString.body()).contains("params"),
                "body 非对象 params 字符串应 400: " + badString.body());

            var badArray = post(port, "/api/backtest/jobs",
                "{" + jobsBase + ",\"params\":[1,2]}");
            assertEquals(400, badArray.statusCode(), badArray.body());
            assertTrue(errorText(badArray.statusCode(), badArray.body()).contains("params"),
                "body JSON 数组 params 应 400: " + badArray.body());

            var goodJobs = post(port, "/api/backtest/jobs",
                "{" + jobsBase + ",\"params\":{\"w\":10}}");
            String goodJobsErr = errorText(goodJobs.statusCode(), goodJobs.body());
            assertEquals(400, goodJobs.statusCode(), goodJobs.body());
            assertTrue(goodJobsErr.contains("custom:fa@2"),
                "body 合法 params 应通过解析并进入画像 ref 校验: " + goodJobsErr);
            assertEquals(jobsBefore, jobCount(port), "校验失败均不得创建 job");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void backtestEntriesValidateDslParamsBeforeCoverage(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            var reg = new FactorDslRegistry(com.jujin.harness.kernel.DataLayout.factorsDir());
            assertTrue(reg.createDraft("fa", "fa", "",
                "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
                List.of(), "u").ok());
            assertTrue(reg.markValidated("fa", 1, "v").ok());

            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            assertEquals(201, post(port, "/api/factors/profiles",
                "{\"id\":\"pfa\",\"name\":\"pfa\",\"weights\":{\"custom:fa@1\":1}}")
                .statusCode());
            int jobsBefore = jobCount(port);

            String baseRun = "/api/backtest/run?profileId=pfa&strategy=momentum"
                + "&start=2026-01-01&end=2026-02-01&params=";
            record Bad(String json, String reason) {}
            for (var b : List.of(
                    new Bad("{\"w\":999}", "超出范围"),
                    new Bad("{\"w\":\"abc\"}", "参数类型不兼容"),
                    new Bad("{\"zzz\":1}", "未知参数"),
                    new Bad("{\"w\":2.5}", "必须是整数"),
                    new Bad("{\"custom:fa@1\":{\"w\":[1,2]}}", "仅支持 JSON 标量"))) {
                var resp = post(port, baseRun + java.net.URLEncoder.encode(b.json(),
                    StandardCharsets.UTF_8), "");
                String err = errorText(resp.statusCode(), resp.body());
                assertEquals(400, resp.statusCode(), "run params " + b.json() + ": " + err);
                assertTrue(err.contains(b.reason()),
                    "run 错误应含参数原因 " + b.reason() + ": " + err);
                assertFalse(err.contains("复权因子"),
                    "参数错误必须早于复权因子校验: " + err);
            }

            for (var b : List.of(
                    new Bad("{\"w\":999}", "超出范围"),
                    new Bad("{\"zzz\":1}", "未知参数"),
                    new Bad("{\"custom:fa@1\":{\"w\":[1,2]}}", "仅支持 JSON 标量"))) {
                String body = "{\"profileId\":\"pfa\",\"strategy\":\"momentum\","
                    + "\"start\":\"2026-01-01\",\"end\":\"2026-02-01\",\"params\":"
                    + b.json() + "}";
                var resp = post(port, "/api/backtest/jobs", body);
                String err = errorText(resp.statusCode(), resp.body());
                assertEquals(400, resp.statusCode(), "jobs params " + b.json() + ": " + err);
                assertTrue(err.contains(b.reason()),
                    "jobs 错误应含参数原因 " + b.reason() + ": " + err);
                assertFalse(err.contains("复权因子"),
                    "参数错误必须早于复权因子校验: " + err);
            }

            // params 无 profileId → 400（不得静默忽略）。
            var runNoProfile = post(port, "/api/backtest/run?strategy=momentum"
                + "&start=2026-01-01&end=2026-02-01&params="
                + java.net.URLEncoder.encode("{\"w\":10}", StandardCharsets.UTF_8), "");
            String noProfileRunErr = errorText(runNoProfile.statusCode(), runNoProfile.body());
            assertEquals(400, runNoProfile.statusCode(), runNoProfile.body());
            assertTrue(noProfileRunErr.contains("params")
                    && noProfileRunErr.contains("profileId"), noProfileRunErr);
            assertFalse(noProfileRunErr.contains("复权因子"), noProfileRunErr);

            var jobsNoProfile = post(port, "/api/backtest/jobs",
                "{\"strategy\":\"momentum\",\"start\":\"2026-01-01\","
                    + "\"end\":\"2026-02-01\",\"params\":{\"w\":10}}");
            String noProfileJobErr = errorText(jobsNoProfile.statusCode(), jobsNoProfile.body());
            assertEquals(400, jobsNoProfile.statusCode(), jobsNoProfile.body());
            assertTrue(noProfileJobErr.contains("params")
                    && noProfileJobErr.contains("profileId"), noProfileJobErr);
            assertFalse(noProfileJobErr.contains("复权因子"), noProfileJobErr);

            assertEquals(jobsBefore, jobCount(port), "参数校验失败均不得创建 job");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void submitBacktestToolSchemaAndUnknownProfileFailure(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            var jobs = app.get(com.jujin.harness.app.backtest.BacktestRunService.class);
            var ability = new com.jujin.harness.app.backtest.BacktestAbility(
                jobs, null, null, dir);
            var tool = ability.tools(Ability.Bindings.NONE).stream()
                .filter(t -> t.name().equals("submit_backtest")).findFirst().orElseThrow();
            Object props = tool.inputSchemaMap().get("properties");
            assertTrue(props instanceof Map<?, ?>);
            var names = ((Map<?, ?>) props).keySet().stream().map(String::valueOf).toList();
            assertTrue(names.contains("profileId"),
                "submit_backtest schema 应含可选 profileId: " + names);
            assertTrue(names.contains("profileFingerprint"),
                "submit_backtest schema 应含可选 profileFingerprint: " + names);
            assertTrue(names.contains("params"),
                "submit_backtest schema 应含可选 params: " + names);

            var reply = tool.executeReply(JsonUtils.parseObject(
                "{\"strategy\":\"momentum\",\"profileId\":\"missing\"}"));
            assertFalse(reply.ok(), "未知 profileId 调用应失败: " + reply.text());
            assertTrue(reply.text().contains("画像") || reply.text().contains("不存在"),
                "失败文案应含画像/不存在: " + reply.text());

            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var face = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                    Ability.Bindings.of(Map.of("market", com.jujin.harness.market.Market.CN,
                        "account", "default", "userId", "e5b2-face")));
            assertEquals(89, face.tools().size(), "chat 工具面仍应 89");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
