package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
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

/**
 * E3 自定义评分画像/因子筛选 API 黑盒契约（预期：未实现时红）。
 * 覆盖 POST/GET profiles、GET /api/screen/factor、既有 /api/screen 不变、chat 89、screen_factor 工具。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class FactorScreenApiContractTest {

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

    private static HttpResponse<String> delete(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path)).DELETE().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStats(com.jujin.freeway.commons.json.JsonObject body) {
        for (String key : List.of("scanned", "scored", "skipped", "errors", "dbRejected")) {
            assertNotNull(body.get(key), "响应缺少统计字段 " + key + ": " + body);
            assertTrue(body.get(key) instanceof Number,
                key + " 应为数字: " + body.get(key));
        }
    }


    private static void seedFaFactor() {
        var reg = new com.jujin.harness.factor.dsl.FactorDslRegistry(
            com.jujin.harness.kernel.DataLayout.factorsDir());
        var draft = reg.createDraft("fa", "fa", "", "factor fa { value: close; }",
            List.of(), "u");
        assertTrue(draft.ok(), draft.code() + " " + draft.message());
        assertTrue(reg.markValidated("fa", 1, "v").ok());
    }

    private static final String PROFILE = "{\"id\":\"p1\",\"name\":\"我的画像\","
        + "\"weights\":{\"momentum\":0.4,\"custom:fa@1\":0.6}}";

    @Test
    void profileCrudAndScreenEndpoints(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            var reg = new com.jujin.harness.factor.dsl.FactorDslRegistry(
                com.jujin.harness.kernel.DataLayout.factorsDir());
            var draft = reg.createDraft("fa", "fa", "", "factor fa { value: close; }",
                List.of(), "u");
            assertTrue(draft.ok(), draft.code() + " " + draft.message());
            assertTrue(reg.markValidated("fa", 1, "v").ok());
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var create = post(port, "/api/factors/profiles", PROFILE);
            assertTrue(create.statusCode() == 201 || create.statusCode() == 200,
                "POST /api/factors/profiles 应实现: " + create.statusCode() + " " + create.body());
            var body = JsonUtils.parseObject(create.body());
            assertTrue(body.getBoolean("ok"));
            assertEquals("p1", body.getObject("profile").getString("id"));

            assertEquals(409, post(port, "/api/factors/profiles", PROFILE).statusCode(),
                "重复 id 应 409");
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"Bad ID\",\"name\":\"x\",\"weights\":{\"momentum\":1}}").statusCode());
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"empty\",\"name\":\"x\",\"weights\":{}}").statusCode());
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"badw\",\"name\":\"x\",\"weights\":{\"nope\":1}}").statusCode());

            var get = get(port, "/api/factors/profiles/p1");
            assertEquals(200, get.statusCode(), get.body());
            assertEquals("我的画像", JsonUtils.parseObject(get.body())
                .getObject("profile").getString("name"));
            assertEquals(404, get(port, "/api/factors/profiles/missing").statusCode());
            assertEquals(200, get(port, "/api/factors/profiles").statusCode(),
                "列表接口可选，未实现可 404；当前期望 200 以钉住契约");

            var screen = get(port, "/api/screen/factor?profileId=p1&date=2026-12-01&limit=5");
            assertEquals(200, screen.statusCode(), "GET /api/screen/factor: " + screen.body());
            var s = JsonUtils.parseObject(screen.body());
            assertEquals("p1", s.getString("profileId"));
            assertEquals("2026-12-01", s.getString("date"));
            assertNotNull(s.get("matched"));
            assertNotNull(s.getArray("rows"));
            assertEquals(404, get(port,
                "/api/screen/factor?profileId=missing&date=2026-12-01").statusCode());

            // 既有 /api/screen 行为不变
            int old = get(port, "/api/screen?market=CN&limit=5").statusCode();
            assertTrue(old == 200 || old == 400, "既有 /api/screen 不得 404/500: " + old);

            // chat 仍 89
            var face = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                    Ability.Bindings.of(Map.of("market", com.jujin.harness.market.Market.CN,
                        "account", "default", "userId", "e3-face")));
            assertEquals(89, face.tools().size());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void profileCrudLifecycleAndValidation(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            seedFaFactor();
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var created = post(port, "/api/factors/profiles", PROFILE);
            assertTrue(created.statusCode() == 200 || created.statusCode() == 201,
                "创建画像: " + created.statusCode() + " " + created.body());

            var updated = put(port, "/api/factors/profiles/p1",
                "{\"name\":\"改名后\",\"weights\":{\"momentum\":1.0}}");
            assertTrue(updated.statusCode() == 200,
                "PUT 修改画像: " + updated.statusCode() + " " + updated.body());
            var get = get(port, "/api/factors/profiles/p1");
            assertEquals(200, get.statusCode(), get.body());
            var profile = JsonUtils.parseObject(get.body()).getObject("profile");
            assertEquals("改名后", profile.getString("name"));
            assertEquals(1.0, profile.getObject("weights").getDouble("momentum"));

            var deleted = delete(port, "/api/factors/profiles/p1");
            assertTrue(deleted.statusCode() == 200 || deleted.statusCode() == 204,
                "DELETE 画像: " + deleted.statusCode() + " " + deleted.body());
            assertEquals(404, get(port, "/api/factors/profiles/p1").statusCode());
            assertEquals(404, delete(port, "/api/factors/profiles/p1").statusCode(),
                "重复 DELETE 应 404");
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void profileCreateRejectsAndConflicts(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            seedFaFactor();
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            assertEquals(201, post(port, "/api/factors/profiles", PROFILE).statusCode());
            assertEquals(409, post(port, "/api/factors/profiles", PROFILE).statusCode());
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"bad_w\",\"name\":\"x\",\"weights\":{\"momentum\":0.5,\"value\":\"abc\"}}")
                .statusCode(), "混合非数字 weight 必须 400");
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"str_w\",\"name\":\"x\",\"weights\":{\"momentum\":\"0.5\"}}")
                .statusCode(), "字符串 weight 必须 400");
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"unknown_w\",\"name\":\"x\",\"weights\":{\"nope\":1}}").statusCode());
            assertEquals(400, post(port, "/api/factors/profiles",
                "{\"id\":\"empty_w\",\"name\":\"x\",\"weights\":{}}").statusCode());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void concurrentCreateAllowsSingleWinner(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            seedFaFactor();
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var ready = new java.util.concurrent.CountDownLatch(1);
            var results = new java.util.concurrent.Future[2];
            for (int i = 0; i < 2; i++) {
                results[i] = pool.submit(() -> {
                    ready.await();
                    return post(port, "/api/factors/profiles", PROFILE).statusCode();
                });
            }
            ready.countDown();
            int success = 0;
            int conflict = 0;
            for (var f : results) {
                int status = (Integer) f.get(10, java.util.concurrent.TimeUnit.SECONDS);
                if (status == 200 || status == 201) success++;
                else if (status == 409) conflict++;
            }
            assertEquals(1, success, "并发同 id 只能一个成功");
            assertEquals(1, conflict, "另一个必须 409");

            Path file = com.jujin.harness.kernel.DataLayout.factorsDir()
                .resolve("profiles").resolve("p1.json");
            assertTrue(Files.isRegularFile(file), "胜者文件应存在: " + file);
            var saved = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            assertNotNull(saved, "落盘文件必须是完整可解析 JSON");
            assertEquals("p1", saved.getString("id"));
            assertFalse(saved.getObject("weights").keySet().isEmpty(), "weights 不得为空");
            try (var files = Files.list(file.getParent())) {
                assertFalse(files.anyMatch(p -> p.getFileName().toString().contains(".tmp")),
                    "不得残留半截临时文件");
            }
        } finally {
            pool.shutdownNow();
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void screenFactorValidatesAndReportsStats(@TempDir Path dir) throws Exception {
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
                "{\"id\":\"stats\",\"name\":\"统计\",\"weights\":{\"momentum\":1}}").statusCode());

            assertEquals(400, get(port,
                "/api/screen/factor?profileId=stats&date=2099-01-01").statusCode(),
                "未来 date 应 400");
            for (String min : List.of("NaN", "Infinity", "150")) {
                assertEquals(400, get(port,
                    "/api/screen/factor?profileId=stats&date=2026-12-01&minScore=" + min)
                    .statusCode(), "minScore=" + min + " 应 400");
            }
            assertEquals(400, get(port,
                "/api/screen/factor?profileId=stats&date=2026-12-01&limit=0").statusCode());
            assertEquals(400, get(port,
                "/api/screen/factor?profileId=stats&date=2026-12-01&limit=101").statusCode());

            var empty = get(port, "/api/screen/factor?profileId=stats&date=2026-12-01");
            assertEquals(200, empty.statusCode(), empty.body());
            var body = JsonUtils.parseObject(empty.body());
            assertEquals(0, body.getInt("matched"));
            assertStats(body);

            var tool = new FactorRunAbility(null, app.get(CustomScreenService.class))
                .tools(Ability.Bindings.NONE).stream()
                .filter(t -> t.name().equals("screen_factor")).findFirst().orElseThrow();
            var reply = tool.executeReply(JsonUtils.parseObject(
                "{\"profileId\":\"stats\",\"date\":\"2026-12-01\"}"));
            assertTrue(reply.ok(), reply.text());
            var toolBody = JsonUtils.parseObject(reply.text());
            assertEquals(0, toolBody.getInt("matched"));
            assertStats(toolBody);
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void existingScreenRouteAndChatFaceUnchanged(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var old = get(port, "/api/screen?market=CN&limit=5");
            assertEquals(200, old.statusCode(), "既有 /api/screen: " + old.body());
            var shape = JsonUtils.parseObject(old.body());
            for (String key : List.of("criteria", "scanned", "matched", "cached", "source",
                "asOf", "degraded", "stocks", "note")) {
                assertNotNull(shape.get(key), "既有 /api/screen 缺字段 " + key + ": " + old.body());
            }

            var face = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                    Ability.Bindings.of(Map.of("market", com.jujin.harness.market.Market.CN,
                        "account", "default", "userId", "e3-face")));
            assertEquals(89, face.tools().size());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void screenFactorToolContract() throws Exception {
        var call = new Object() {
            String profileId;
            String date;
            Double minScore;
            Integer limit;
            Map<String, ?> params;
        };
        CustomScreenService fake = (profileId, date, minScore, limit, params) -> {
            call.profileId = profileId;
            call.date = date;
            call.minScore = minScore;
            call.limit = limit;
            call.params = params;
            return Map.of("profileId", profileId, "date", date, "matched", 0, "rows", List.of());
        };
        var tool = new FactorRunAbility(null, fake)
            .tools(Ability.Bindings.of(Map.of("userId", "u")))
            .stream().filter(t -> t.name().equals("screen_factor")).findFirst().orElseThrow();
        Object props = tool.inputSchemaMap().get("properties");
        assertTrue(((Map<?, ?>) props).keySet().stream().map(String::valueOf).toList()
            .containsAll(List.of("profileId", "date", "minScore", "limit", "params")),
            "screen_factor 参数应含 minScore/params: " + props);
        assertTrue(tool.readOnly());
        var reply = tool.executeReply(JsonUtils.parseObject(
            "{\"profileId\":\"p1\",\"date\":\"2026-12-01\",\"minScore\":60,"
                + "\"limit\":5,\"params\":{\"w\":2}}"));
        assertTrue(reply.ok(), "screen_factor 应接实现: " + reply.text());
        var body = JsonUtils.parseObject(reply.text());
        assertTrue(body.getBoolean("ok"));
        assertEquals("p1", body.getString("profileId"));
        assertEquals("2026-12-01", body.getString("date"));
        assertEquals(0, body.getInt("matched"));
        assertNotNull(body.getArray("rows"));
        assertEquals("p1", call.profileId);
        assertEquals("2026-12-01", call.date);
        assertEquals(60.0, call.minScore);
        assertEquals(5, call.limit);
        assertNotNull(call.params, "fake 应捕获透传 params");
        assertEquals(2, ((Number) call.params.get("w")).intValue());

        // 4 参旧调用走 default 委托（params 为空 map）。
        var legacy = fake.screen("p2", "2026-12-02", null, null);
        assertEquals("p2", legacy.get("profileId"));
        assertEquals(Map.of(), call.params, "4 参 screen 应委托 5 参并传空 params");
    }

    @Test
    void screenFactorToolParsesParamsAndValidatesArguments() throws Exception {
        var seen = new Object() {
            Map<String, ?> params;
        };
        CustomScreenService fake = (profileId, date, minScore, limit, params) -> {
            seen.params = params;
            return Map.of("profileId", profileId, "date", date, "matched", 0, "rows", List.of());
        };
        var tool = new FactorRunAbility(null, fake)
            .tools(Ability.Bindings.of(Map.of("userId", "u")))
            .stream().filter(t -> t.name().equals("screen_factor")).findFirst().orElseThrow();

        // 合法 JSON 字符串 params → 解析为 map 并透传。
        var valid = JsonUtils.parseObject("{\"profileId\":\"p1\",\"date\":\"2026-12-01\"}");
        valid.put("params", "{\"w\":2}");
        var okReply = tool.executeReply(valid);
        assertTrue(okReply.ok(), okReply.text());
        assertNotNull(seen.params, "service 应收到解析后的 params");
        assertEquals(2, ((Number) seen.params.get("w")).intValue());

        // 空字符串 / 空白 → 空 params 正常调用。
        for (String blank : List.of("", "   ")) {
            seen.params = null;
            var args = JsonUtils.parseObject("{\"profileId\":\"p1\",\"date\":\"2026-12-01\"}");
            args.put("params", blank);
            var r = tool.executeReply(args);
            assertTrue(r.ok(), "空白 params 应按空处理: " + r.text());
            assertNotNull(seen.params);
            assertTrue(seen.params.isEmpty(), "空参数应传空 map: " + seen.params);
        }

        // 非法 JSON / 非对象 / null value / 非法类型 / 非有限数值 → INVALID_ARGUMENT 且不抛异常。
        for (String badRaw : List.of("{bad", "[1,2]", "123", "\"str\"", "null",
                "{\"w\":null}", "{\"w\":\"x\",\"bad\":{\"a\":null}}")) {
            var args = JsonUtils.parseObject("{\"profileId\":\"p1\",\"date\":\"2026-12-01\"}");
            args.put("params", badRaw);
            var r = tool.executeReply(args);
            assertFalse(r.ok(), "非法 params 字符串应失败: " + badRaw + " → " + r.text());
            assertEquals(com.jujin.harness.agent.tool.ToolErrorKind.INVALID_ARGUMENT,
                r.errorKind(), badRaw + " → " + r.text());
            assertTrue(r.text().contains("INVALID_ARGUMENT"), r.text());
        }
        for (Object badValue : List.of(123, Map.of("w", Double.NaN),
                Map.of("w", Double.POSITIVE_INFINITY))) {
            var args = JsonUtils.parseObject("{\"profileId\":\"p1\",\"date\":\"2026-12-01\"}");
            args.put("params", badValue);
            var r = tool.executeReply(args);
            assertFalse(r.ok(), "非法 params 值应失败: " + badValue + " → " + r.text());
            assertEquals(com.jujin.harness.agent.tool.ToolErrorKind.INVALID_ARGUMENT,
                r.errorKind(), String.valueOf(badValue) + " → " + r.text());
        }

        // 非法日期 / 未来日期 → INVALID_ARGUMENT，不抛异常。
        for (String badDate : List.of("not-a-date", "2099-01-01")) {
            var args = JsonUtils.parseObject("{\"profileId\":\"p1\",\"date\":\"" + badDate + "\"}");
            var r = tool.executeReply(args);
            assertFalse(r.ok(), "非法/未来日期应失败: " + badDate + " → " + r.text());
            assertEquals(com.jujin.harness.agent.tool.ToolErrorKind.INVALID_ARGUMENT,
                r.errorKind(), r.text());
            assertTrue(r.text().contains("INVALID_ARGUMENT"), r.text());
        }
    }
}
