package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.kernel.DataLayout;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E6 /api/strategies CRUD 与 strategySpecId 回测入口契约。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class StrategyRegistryApiContractTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY",
        "factor.gc.draftDays", "factor.gc.validatedDays", "factor.gc.deprecatedDays",
        "factor.gc.retiredDays", "factor.gc.deletedDays");

    @TempDir
    Path dir;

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

    private static com.jujin.freeway.boot.AppRuntime startApp() throws Exception {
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

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return req(port, "GET", path, null);
    }

    private static HttpResponse<String> post(int port, String path, String body) throws Exception {
        return req(port, "POST", path, body == null ? "" : body);
    }

    private static HttpResponse<String> put(int port, String path, String body) throws Exception {
        return req(port, "PUT", path, body);
    }

    private static HttpResponse<String> delete(int port, String path) throws Exception {
        return req(port, "DELETE", path, null);
    }

    private static JsonObject specBody(String response) {
        var o = JsonUtils.parseObject(response);
        assertNotNull(o, "响应应为 JSON: " + response);
        var s = o.getObject("spec");
        if (s == null) s = o.getObject("strategy");
        return s != null ? s : o;
    }

    private static String specJson(String id, String base, String profileId, String paramsJson,
                                   String strategyParamsJson, String tagsJson) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + id + "\",\"description\":\"d\","
            + "\"baseStrategy\":\"" + base + "\""
            + (profileId == null ? "" : ",\"profileId\":\"" + profileId + "\"")
            + (paramsJson == null ? "" : ",\"params\":" + paramsJson)
            + (strategyParamsJson == null ? "" : ",\"strategyParams\":" + strategyParamsJson)
            + (tagsJson == null ? "" : ",\"tags\":" + tagsJson) + "}";
    }

    @Test
    void strategyCrudAndBacktestEntryContract() throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            var dsl = new FactorDslRegistry(DataLayout.factorsDir());
            var fa = dsl.createDraft("fa", "fa", "",
                "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
                List.of(), "test");
            assertTrue(fa.ok(), fa.code() + " " + fa.message());
            assertTrue(dsl.markValidated("fa", 1, "test").ok());
            var profiles = new CustomScoringProfileStore(
                DataLayout.factorsDir().resolve("profiles"), dsl);
            profiles.create(new CustomScoringProfile("p1", "p1", Map.of("custom:fa@1", 1.0)));
            String fp = CustomScoringProfileStore.fingerprint(profiles.get("p1"));

            app = startApp();
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            // POST 201
            var created = post(port, "/api/strategies",
                specJson("s1", "momentum", "p1", "{\"w\":3}",
                    "{\"capital\":500000,\"trailingStop\":false}", "[\"trend\"]"));
            assertEquals(201, created.statusCode(),
                "创建策略应 201: " + created.statusCode() + " " + created.body());
            var spec = specBody(created.body());
            assertEquals("s1", spec.getString("id"));
            assertEquals("momentum", spec.getString("baseStrategy"));
            assertEquals("p1", spec.getString("profileId"));
            assertEquals(fp, spec.getString("profileFingerprint"),
                "profileFingerprint 应由 registry 计算: " + created.body());

            // 重复 409
            var dup = post(port, "/api/strategies",
                specJson("s1", "momentum", "p1", "{\"w\":3}", null, null));
            assertEquals(409, dup.statusCode(), dup.body());

            // 字段类型非法：POST/PUT 均 400（不得被宽松解析吞掉）。
            var typeBadBodies = new ArrayList<String>();
            typeBadBodies.add("\"strategyParams\":\"abc\"");
            typeBadBodies.add("\"strategyParams\":[]");
            typeBadBodies.add("\"params\":[]");
            typeBadBodies.add("\"params\":\"abc\"");
            typeBadBodies.add("\"tags\":\"x\"");
            typeBadBodies.add("\"tags\":[null]");
            typeBadBodies.add("\"name\":123");
            typeBadBodies.add("\"description\":123");
            typeBadBodies.add("\"profileId\":123");
            typeBadBodies.add("\"createdAt\":\"notnum\"");
            for (int i = 0; i < typeBadBodies.size(); i++) {
                String extra = typeBadBodies.get(i);
                String id = "tb" + i;
                String postBody = "{\"id\":\"" + id + "\",\"baseStrategy\":\"momentum\","
                    + (extra.startsWith("\"name\"") ? "" : "\"name\":\"n\",")
                    + extra + "}";
                var pr = post(port, "/api/strategies", postBody);
                assertEquals(400, pr.statusCode(), "POST 类型非法应 400: " + postBody + " -> " + pr.body());
                assertEquals(404, get(port, "/api/strategies/" + id).statusCode(),
                    "类型非法不得落盘: " + id);

                String putBody = "{\"id\":\"s1\",\"baseStrategy\":\"momentum\","
                    + (extra.startsWith("\"name\"") ? "" : "\"name\":\"n\",")
                    + extra + "}";
                var ur = put(port, "/api/strategies/s1", putBody);
                assertEquals(400, ur.statusCode(), "PUT 类型非法应 400: " + putBody + " -> " + ur.body());
                assertEquals("momentum", specBody(get(port, "/api/strategies/s1").body())
                    .getString("baseStrategy"), "非法 PUT 不得修改 s1");
            }

            // 服务端时间戳：忽略 body createdAt/updatedAt；update 保持 createdAt、递增 updatedAt。
            var tsCreate = post(port, "/api/strategies",
                "{\"id\":\"ts1\",\"name\":\"ts1\",\"baseStrategy\":\"momentum\","
                    + "\"createdAt\":123,\"updatedAt\":123}");
            assertEquals(201, tsCreate.statusCode(), tsCreate.body());
            var tsSpec = specBody(tsCreate.body());
            long createdTs = ((Number) tsSpec.toMap().get("createdAt")).longValue();
            long updatedTs = ((Number) tsSpec.toMap().get("updatedAt")).longValue();
            assertTrue(createdTs > 0 && createdTs != 123, "createdAt 应为服务端时间: " + createdTs);
            assertTrue(updatedTs > 0 && updatedTs != 123, "updatedAt 应为服务端时间: " + updatedTs);
            var tsGet = specBody(get(port, "/api/strategies/ts1").body());
            assertEquals(createdTs, ((Number) tsGet.toMap().get("createdAt")).longValue());
            assertEquals(updatedTs, ((Number) tsGet.toMap().get("updatedAt")).longValue());
            Path tsFile = DataLayout.strategiesDir().resolve("ts1/v1.json");
            if (!Files.isRegularFile(tsFile)) {
                try (var walk = Files.walk(DataLayout.strategiesDir())) {
                    tsFile = walk.filter(Files::isRegularFile)
                        .filter(x -> x.getFileName().toString().equals("v1.json")
                            && x.getParent() != null
                            && x.getParent().getFileName().toString().equals("ts1"))
                        .findFirst().orElse(null);
                }
            }
            assertNotNull(tsFile, "strategies/ts1/v1.json 应落盘");
            var tsDisk = JsonUtils.parseObject(Files.readString(tsFile, StandardCharsets.UTF_8));
            assertEquals(createdTs, ((Number) tsDisk.toMap().get("createdAt")).longValue(),
                "落盘 createdAt 应为服务端时间");
            Thread.sleep(5);
            var tsUpd = put(port, "/api/strategies/ts1",
                "{\"id\":\"ts1\",\"name\":\"ts1-renamed\",\"baseStrategy\":\"momentum\"}");
            assertEquals(200, tsUpd.statusCode(), tsUpd.body());
            var tsAfter = specBody(get(port, "/api/strategies/ts1").body());
            assertEquals(createdTs, ((Number) tsAfter.toMap().get("createdAt")).longValue(),
                "update 后 createdAt 不得变化");
            assertTrue(((Number) tsAfter.toMap().get("updatedAt")).longValue() > updatedTs,
                "update 后 updatedAt 应增长");

            // 非法 400（坏 id / 未知 base / 缺 name / 坏 strategyParams / 未知 profile）
            for (String bad : List.of(
                    specJson("BAD", "momentum", null, null, null, null),
                    specJson("bad_base", "nope", null, null, null, null),
                    "{\"id\":\"noname\",\"baseStrategy\":\"momentum\"}",
                    specJson("bad_sp", "momentum", null, null, "{\"foo\":1}", null),
                    specJson("bad_prof", "momentum", "missing", null, null, null),
                    specJson("bad_params", "momentum", "p1", "{\"w\":999}", null, null))) {
                var r = post(port, "/api/strategies", bad);
                assertEquals(400, r.statusCode(), "应 400: " + bad + " -> " + r.body());
            }

            // GET 列表 / 详情 / 404
            var list = get(port, "/api/strategies");
            assertEquals(200, list.statusCode(), list.body());
            var listJson = JsonUtils.parseObject(list.body());
            assertTrue(list.body().contains("s1"), "列表应含 s1: " + list.body());
            assertNotNull(listJson);
            var one = get(port, "/api/strategies/s1");
            assertEquals(200, one.statusCode(), one.body());
            assertEquals("s1", specBody(one.body()).getString("id"));
            assertEquals(404, get(port, "/api/strategies/missing").statusCode());

            // PUT 更新 200 / 404 / 400
            var upd = put(port, "/api/strategies/s1",
                specJson("s1", "value", "p1", "{\"w\":4}",
                    "{\"capital\":800000}", "[\"a\",\"b\"]"));
            assertTrue(upd.statusCode() == 200, "update: " + upd.statusCode() + " " + upd.body());
            var after = specBody(get(port, "/api/strategies/s1").body());
            assertEquals("value", after.getString("baseStrategy"));
            assertEquals(404, put(port, "/api/strategies/missing",
                specJson("missing", "momentum", null, null, null, null)).statusCode());
            assertEquals(400, put(port, "/api/strategies/s1",
                specJson("s1", "nope", "p1", "{\"w\":4}", null, null)).statusCode());

            // E8：回测解析需要 published 版本；先把 s1 发布。
            var pubS1 = post(port, "/api/strategies/s1/publish", "{}");
            assertEquals(200, pubS1.statusCode(), pubS1.body());

            // 单策略入口：未知 spec / 禁止覆盖项 → 400，且不创建 job。
            var jobsBefore = JsonUtils.parseObject(get(port, "/api/backtest/jobs").body());
            int countBefore = jobsBefore.getArray("jobs") == null
                ? 0 : jobsBefore.getArray("jobs").size();
            String startEnd = "&start=2026-03-02&end=2026-03-31";
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=missing"
                + startEnd, "").statusCode(), "未知 strategySpecId run 应 400");
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=s1&strategy=value"
                + startEnd, "").statusCode(), "run 覆盖 strategy 应 400");
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=s1&profileId=p1"
                + startEnd, "").statusCode(), "run 覆盖 profileId 应 400");
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=s1&params=%7B%22w%22%3A4%7D"
                + startEnd, "").statusCode(), "run 覆盖 params 应 400");
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=s1&profileFingerprint=x"
                + startEnd, "").statusCode(), "run 覆盖 profileFingerprint 应 400");
            assertEquals(400, post(port, "/api/backtest/jobs",
                "{\"strategySpecId\":\"missing\",\"start\":\"2026-03-02\",\"end\":\"2026-03-31\"}")
                .statusCode(), "jobs 未知 strategySpecId 应 400");
            assertEquals(400, post(port, "/api/backtest/jobs",
                "{\"strategySpecId\":\"s1\",\"strategy\":\"value\","
                    + "\"start\":\"2026-03-02\",\"end\":\"2026-03-31\"}").statusCode(),
                "jobs 覆盖 strategy 应 400");
            var jobsAfter = JsonUtils.parseObject(get(port, "/api/backtest/jobs").body());
            int countAfter = jobsAfter.getArray("jobs") == null
                ? 0 : jobsAfter.getArray("jobs").size();
            assertEquals(countBefore, countAfter, "400 失败请求不得创建 job");

            // E8：最新为 published 时 DELETE →400 INVALID_ARGUMENT，不删除；draft 才可删。
            var delPublished = delete(port, "/api/strategies/s1");
            assertEquals(400, delPublished.statusCode(), delPublished.body());
            assertEquals(200, get(port, "/api/strategies/s1").statusCode(),
                "published 策略不得被删除");
            assertEquals(201, post(port, "/api/strategies",
                specJson("sdraft", "momentum", "p1", "{\"w\":3}", null, null)).statusCode());
            assertEquals(200, delete(port, "/api/strategies/sdraft").statusCode());
            assertEquals(404, get(port, "/api/strategies/sdraft").statusCode());
            assertEquals(404, delete(port, "/api/strategies/sdraft").statusCode());

            // submit_backtest 工具新增 strategySpecId 参数/描述。
            var ability = new com.jujin.harness.app.backtest.BacktestAbility(null, null, null, dir);
            var tool = ability.tools(
                    com.jujin.harness.agent.ability.Ability.Bindings.NONE).stream()
                .filter(t -> t.name().equals("submit_backtest")).findFirst().orElseThrow();
            Object props = tool.inputSchemaMap().get("properties");
            assertTrue(props instanceof Map<?, ?>);
            assertTrue(((Map<?, ?>) props).containsKey("strategySpecId"),
                "submit_backtest schema 应含 strategySpecId: " + ((Map<?, ?>) props).keySet());
            assertTrue(tool.description().contains("strategySpecId")
                    || tool.description().contains("策略预设")
                    || tool.description().contains("策略配置"),
                "submit_backtest 描述应说明 strategySpecId: " + tool.description());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
