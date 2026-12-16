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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** E8 StrategySpec 版本化/生命周期/GC HTTP 契约。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class StrategyLifecycleApiContractTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY",
        "strategy.gc.draftDays", "strategy.gc.retiredDays",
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
        System.setProperty("strategy.gc.draftDays", "0");
        System.setProperty("strategy.gc.retiredDays", "0");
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

    private static String specJson(String id, String name, String base, String profileId,
                                   String paramsJson, String strategyParamsJson) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"baseStrategy\":\""
            + base + "\"" + (profileId == null ? "" : ",\"profileId\":\"" + profileId + "\"")
            + (paramsJson == null ? "" : ",\"params\":" + paramsJson)
            + (strategyParamsJson == null ? "" : ",\"strategyParams\":" + strategyParamsJson)
            + "}";
    }

    private Path findFile(String name) throws Exception {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().equals(name))
                .findFirst().orElse(null);
        }
    }

    private static List<Map<String, Object>> jsonLines(Path file) throws Exception {
        var out = new ArrayList<Map<String, Object>>();
        if (!Files.exists(file)) return out;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            var o = JsonUtils.parseObject(line);
            if (o != null) out.add(o.toMap());
        }
        return out;
    }

    @Test
    void versionLifecycleHttpAndGcContract() throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            var dsl = new FactorDslRegistry(DataLayout.factorsDir());
            assertTrue(dsl.createDraft("fa", "fa", "",
                "factor fa { params: { w: int = 3 [1, 10]; } value: ts_mean(close, $w); }",
                List.of(), "test").ok());
            assertTrue(dsl.markValidated("fa", 1, "test").ok());
            assertTrue(dsl.createDraft("fb", "fb", "", "factor fb { value: close; }",
                List.of(), "test").ok());
            assertTrue(dsl.markValidated("fb", 1, "test").ok());
            var profiles = new CustomScoringProfileStore(DataLayout.factorsDir().resolve("profiles"));
            profiles.create(new CustomScoringProfile("p1", "p1", Map.of("custom:fa@1", 1.0)));
            profiles.create(new CustomScoringProfile("p2", "p2", Map.of("custom:fb@1", 1.0)));

            app = startApp();
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var dslBean = app.get(FactorDslRegistry.class);

            // POST 201 v1 DRAFT；create 不登记 active。
            var c1 = post(port, "/api/strategies",
                specJson("s1", "s1", "momentum", "p1", "{\"w\":3}", "{\"capital\":500000}"));
            assertEquals(201, c1.statusCode(), c1.body());
            assertEquals(1, ((Number) specBody(c1.body()).toMap().get("version")).intValue());
            assertEquals("draft", specBody(c1.body()).getString("status"));
            assertFalse(dslBean.hasActiveUsage("fa", 1), "create DRAFT 不得登记 active");

            // GET 默认最新 / ?version=N / list 所有版本。
            assertEquals("draft", specBody(get(port, "/api/strategies/s1").body()).getString("status"));
            assertEquals(200, get(port, "/api/strategies/s1?version=1").statusCode());
            assertEquals(404, get(port, "/api/strategies/s1?version=99").statusCode());
            // P1 status：非法 status / 非法生命周期 create/update →400。
            int bi = 0;
            for (String badStatus : List.of("bogus", "validated", "disabled", "deleted", "purged")) {
                String id = "badst" + (bi++);
                var body = "{\"id\":\"" + id + "\",\"name\":\"n\",\"baseStrategy\":\"momentum\","
                    + "\"status\":\"" + badStatus + "\"}";
                var br = post(port, "/api/strategies", body);
                assertEquals(400, br.statusCode(), "create 非法 status 应 400: " + body + " -> " + br.body());
                assertEquals(404, get(port, "/api/strategies/" + id).statusCode());
                var ub = "{\"id\":\"s1\",\"name\":\"n\",\"baseStrategy\":\"momentum\","
                    + "\"status\":\"" + badStatus + "\"}";
                var ur = put(port, "/api/strategies/s1", ub);
                assertEquals(400, ur.statusCode(), "update 非法 status 应 400: " + ub + " -> " + ur.body());
                assertEquals("draft", specBody(get(port, "/api/strategies/s1").body()).getString("status"));
            }
            // version query 非法/空白行为：非正整数 400；空白视作缺省（最新）。
            assertEquals(400, get(port, "/api/strategies/s1?version=abc").statusCode());
            assertEquals(400, get(port, "/api/strategies/s1?version=0").statusCode());
            assertEquals(400, get(port, "/api/strategies/s1?version=-1").statusCode());
            assertEquals(400, get(port, "/api/strategies/s1?version=1.5").statusCode());
            assertEquals(200, get(port, "/api/strategies/s1?version=").statusCode(),
                "空白 version 查询按缺省处理");
            var list1 = JsonUtils.parseObject(get(port, "/api/strategies").body());
            assertNotNull(list1);
            assertTrue(list1.getArray("strategies") != null,
                "列表应返回 strategies 数组: " + get(port, "/api/strategies").body());
            assertEquals(1, countVersions(list1, "s1"));

            // publish v1 → PUBLISHED + active fa；默认 backtest resolve 才可用。
            var pub1 = post(port, "/api/strategies/s1/publish?version=1", "{}");
            assertEquals(200, pub1.statusCode(), pub1.body());
            assertEquals("published", specBody(pub1.body()).getString("status"));
            assertTrue(dslBean.hasActiveUsage("fa", 1), "publish 应登记 active fa");
            assertEquals(404, post(port, "/api/strategies/missing/publish", "{}").statusCode());

            // PUT published → 新 draft v2（原 v1 不变）；versions 端点创建 v3 或更新。
            var put2 = put(port, "/api/strategies/s1",
                specJson("s1", "s1-v2", "value", "p2", null, "{\"capital\":600000}"));
            assertEquals(200, put2.statusCode(), put2.body());
            assertEquals(2, ((Number) specBody(put2.body()).toMap().get("version")).intValue());
            assertEquals("draft", specBody(put2.body()).getString("status"));
            assertEquals("published", specBody(get(port, "/api/strategies/s1?version=1").body())
                .getString("status"));
            assertEquals(2, countVersions(JsonUtils.parseObject(get(port, "/api/strategies").body()), "s1"));
            assertTrue(dslBean.hasActiveUsage("fa", 1), "新 draft 不得切换 published active");
            assertFalse(dslBean.hasActiveUsage("fb", 1));

            // 未发布的 draft 不可回测（run/jobs/multi 均 400）。
            String se = "start=2026-03-02&end=2026-03-20";
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=s1@2&" + se, "")
                .statusCode(), "draft 版本不得回测");
            assertEquals(400, post(port, "/api/backtest/jobs",
                "{\"strategySpecId\":\"s1@2\",\"start\":\"2026-03-02\",\"end\":\"2026-03-20\"}")
                .statusCode(), "jobs draft 版本应 400");
            assertEquals(400, post(port, "/api/backtest/multi?strategySpecIds=s1@2&"
                + se.replace("&", "&"), "").statusCode(), "multi draft 版本应 400");

            // publish v2（默认最新 DRAFT）→ v1 DEPRECATED，active 切到 fb。
            var pub2 = post(port, "/api/strategies/s1/publish", "{}");
            assertEquals(200, pub2.statusCode(), pub2.body());
            var v2 = specBody(pub2.body());
            assertEquals(2, ((Number) v2.toMap().get("version")).intValue());
            assertEquals("published", v2.getString("status"));
            assertEquals("deprecated", specBody(get(port, "/api/strategies/s1?version=1").body())
                .getString("status"));
            assertFalse(dslBean.hasActiveUsage("fa", 1), "publish v2 后旧 ref active 应清除");
            assertTrue(dslBean.hasActiveUsage("fb", 1));

            // createVersion 端点：创建下一 draft（200/201）。
            var cv = post(port, "/api/strategies/s1/versions",
                specJson("s1", "s1-v3", "momentum", "p1", "{\"w\":3}", null));
            assertTrue(cv.statusCode() == 200 || cv.statusCode() == 201,
                "versions 创建 draft: " + cv.statusCode() + " " + cv.body());
            var cvSpec = specBody(cv.body());
            assertEquals(3, ((Number) cvSpec.toMap().get("version")).intValue());
            assertEquals("draft", cvSpec.getString("status"));
            assertEquals(404, post(port, "/api/strategies/missing/versions",
                specJson("missing", "m", "momentum", null, null, null)).statusCode());

            // retire v2（当前 PUBLISHED）→ RETIRED + 清除 active。
            var ret2 = post(port, "/api/strategies/s1/retire?version=2", "{}");
            assertEquals(200, ret2.statusCode(), ret2.body());
            assertEquals("retired", specBody(ret2.body()).getString("status"));
            assertFalse(dslBean.hasActiveUsage("fb", 1), "retire 当前 published 应清除 active");
            assertEquals(404, post(port, "/api/strategies/missing/retire", "{}").statusCode());

            // backtest resolve：无 published（v1 deprecated/v2 retired/v3 draft）→ 400。
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=s1&" + se, "")
                .statusCode(), "无 PUBLISHED 版本时回测应 400");

            // DELETE 语义：draft 可删；最新 published → 400 INVALID_ARGUMENT。
            var delS1 = delete(port, "/api/strategies/s1");
            assertEquals(200, delS1.statusCode(), "最新为 draft v3 应可删: " + delS1.body());
            assertEquals(404, get(port, "/api/strategies/s1?version=3").statusCode());
            assertEquals(200, get(port, "/api/strategies/s1?version=2").statusCode());
            var delAgain = delete(port, "/api/strategies/s1");
            assertEquals(400, delAgain.statusCode(), "最新非 draft 删除应 400: " + delAgain.body());
            assertTrue(delAgain.body().contains("INVALID_ARGUMENT")
                    || "INVALID_ARGUMENT".equals(JsonUtils.parseObject(delAgain.body()).getString("code")),
                "应 INVALID_ARGUMENT: " + delAgain.body());

            // 准备 GC specimens：gdraft(DRAFT) / gret(PUBLISHED→RETIRED)。
            assertEquals(201, post(port, "/api/strategies",
                specJson("gdraft", "gdraft", "momentum", null, null, null)).statusCode());
            assertEquals(201, post(port, "/api/strategies",
                specJson("gret", "gret", "momentum", null, null, null)).statusCode());
            assertEquals(200, post(port, "/api/strategies/gret/publish", "{}").statusCode());
            assertEquals(200, post(port, "/api/strategies/gret/retire?version=1", "{}").statusCode());

            var gcPreview = get(port, "/api/strategies/gc/preview");
            assertEquals(200, gcPreview.statusCode(), gcPreview.body());
            var prev = JsonUtils.parseObject(gcPreview.body());
            assertTrue(prev.get("generatedAt") instanceof Number, gcPreview.body());
            var cands = prev.getArray("candidates");
            assertNotNull(cands, gcPreview.body());
            @SuppressWarnings("unchecked")
            var counts = (Map<String, Object>) prev.toMap().get("counts");
            assertNotNull(counts, gcPreview.body());
            assertNotNull(counts.get("delete"));
            assertNotNull(counts.get("purge"));
            JsonObject gdCand = null, grCand = null;
            for (Object o : cands.toList()) {
                if (o instanceof Map<?, ?> m) {
                    var j = JsonUtils.parseObject(JsonUtils.toJson(m));
                    for (String key : List.of("id", "version", "ref", "status", "action",
                        "ageDays", "reason")) {
                        assertTrue(j.toMap().containsKey(key),
                            "gc candidate 缺 " + key + ": " + j);
                    }
                    if ("gdraft".equals(j.getString("id"))) gdCand = j;
                    if ("gret".equals(j.getString("id"))) grCand = j;
                }
            }
            assertNotNull(gdCand, "preview 应含过期 draft gdraft: " + gcPreview.body());
            assertEquals("delete", gdCand.getString("action"));
            assertNotNull(grCand, "preview 应含过期 retired gret: " + gcPreview.body());
            assertEquals("purge", grCand.getString("action"));

            // POST gc：body 必须显式 boolean dryRun。
            assertEquals(400, post(port, "/api/strategies/gc", "{}").statusCode());
            assertEquals(400, post(port, "/api/strategies/gc", "{\"dryRun\":\"true\"}").statusCode());
            assertEquals(400, post(port, "/api/strategies/gc", "{bad").statusCode());
            var gcDry = post(port, "/api/strategies/gc", "{\"dryRun\":true}");
            assertEquals(200, gcDry.statusCode(), gcDry.body());
            assertTrue(Files.isRegularFile(DataLayout.strategiesDir().resolve("gdraft/v1.json")),
                "gc dryRun 不得删除文件");
            assertTrue(Files.isRegularFile(DataLayout.strategiesDir().resolve("gret/v1.json")));
            var gcRun = post(port, "/api/strategies/gc", "{\"dryRun\":false,\"actor\":\"ops\"}");
            assertEquals(200, gcRun.statusCode(), gcRun.body());
            assertFalse(Files.exists(DataLayout.strategiesDir().resolve("gdraft/v1.json")),
                "gc 执行应删除过期 draft 文件");
            assertFalse(Files.exists(DataLayout.strategiesDir().resolve("gret/v1.json")),
                "gc 执行应 purge 过期 retired 文件");

            Path tombstones = findFile("tombstones.jsonl");
            assertNotNull(tombstones, "应写 strategies/tombstones.jsonl");
            assertTrue(jsonLines(tombstones).stream().anyMatch(m ->
                    "gret".equals(String.valueOf(m.get("id")))),
                "tombstones 应含 gret: " + jsonLines(tombstones));
            Path audit = findFile("strategies.jsonl");
            assertNotNull(audit, "应写 audit/strategies.jsonl");
            var auditLines = jsonLines(audit);
            assertTrue(auditLines.stream().anyMatch(m ->
                    String.valueOf(m.get("action")).toLowerCase().contains("purge")),
                "audit 应含 purge 动作: " + auditLines);
            for (var line : auditLines) {
                for (String key : List.of("action", "id", "version", "actor", "ts")) {
                    assertTrue(line.containsKey(key), "audit 缺字段 " + key + ": " + line);
                }
                assertFalse(JsonUtils.toJson(line).contains("\"source\""),
                    "audit 不得含源码: " + line);
            }

            // 回测入口：非 published（draft/deleted）→400；未知 spec →400。
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=gret&" + se, "")
                .statusCode(), "已 purge/无 published 的 spec 应 400");
            assertEquals(400, post(port, "/api/backtest/run?strategySpecId=missing&" + se, "")
                .statusCode());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    private static int countVersions(JsonObject list, String id) {
        var arr = list.getArray("strategies");
        if (arr == null) return 0;
        int c = 0;
        for (Object o : arr.toList()) {
            if (o instanceof Map<?, ?> m && id.equals(String.valueOf(m.get("id")))) c++;
        }
        return c;
    }
}
