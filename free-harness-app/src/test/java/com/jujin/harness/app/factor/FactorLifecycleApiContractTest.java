package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.DslStatus;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** E5c-3 HTTP 生命周期契约：CRUD/状态操作/usage/purge/gc/鉴权边界。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class FactorLifecycleApiContractTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY",
        "factor.gc.draftDays", "factor.gc.validatedDays", "factor.gc.deprecatedDays",
        "factor.gc.retiredDays", "factor.gc.deletedDays");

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

    private static HttpResponse<String> delete(int port, String path) throws Exception {
        return req(port, "DELETE", path, null);
    }

    private static JsonObject factorBody(String response) {
        var o = JsonUtils.parseObject(response);
        assertNotNull(o, "响应应为 JSON: " + response);
        var f = o.getObject("factor");
        return f != null ? f : o;
    }

    private static Set<String> candidateRefs(JsonObject body) {
        var out = new LinkedHashSet<String>();
        var arr = body.getArray("candidates");
        if (arr == null) return out;
        for (Object item : arr.toList()) {
            if (item instanceof Map<?, ?> m) {
                Object ref = m.get("ref");
                if (ref == null && m.get("id") != null) {
                    ref = "custom:" + m.get("id") + "@" + m.get("version");
                }
                if (ref != null) out.add(String.valueOf(ref));
            } else if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    @Test
    void factorLifecycleHttpContract(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var registry = app.get(FactorDslRegistry.class);

            // create draft + list/get/usage/404
            String create = "{\"id\":\"fa\",\"name\":\"fa\",\"description\":\"\","
                + "\"source\":\"factor fa { value: close; }\",\"tags\":[],\"owner\":\"tester\"}";
            var created = post(port, "/api/factors", create);
            assertTrue(created.statusCode() == 200 || created.statusCode() == 201,
                "POST /api/factors: " + created.statusCode() + " " + created.body());
            assertEquals("fa", factorBody(created.body()).getString("id"));
            assertEquals("draft", factorBody(created.body()).getString("status"));
            assertEquals(409, post(port, "/api/factors", create).statusCode(),
                "重复 id 应 409");
            assertEquals(400, post(port, "/api/factors",
                "{\"id\":\"bad\",\"name\":\"bad\",\"source\":\"not a factor\"}").statusCode());

            var list = get(port, "/api/factors?status=draft");
            assertEquals(200, list.statusCode(), list.body());
            assertTrue(list.body().contains("fa"));
            var listJson = JsonUtils.parseObject(list.body());
            var listItems = listJson.getArray("factors");
            assertNotNull(listItems, "列表应返回 factors: " + list.body());
            assertFalse(listItems.isEmpty());
            Map<?, ?> faListItem = null;
            for (Object item : listItems.toList()) {
                if (item instanceof Map<?, ?> m && "fa".equals(m.get("id"))) {
                    faListItem = m;
                }
            }
            assertNotNull(faListItem, "列表应含 fa: " + list.body());
            assertFalse(faListItem.containsKey("source"),
                "列表项摘要不得包含 source: " + faListItem.keySet());

            var badStatus = get(port, "/api/factors?status=weird");
            assertEquals(400, badStatus.statusCode(), badStatus.body());

            var single = get(port, "/api/factors/fa");
            assertEquals(200, single.statusCode(), single.body());
            var singleFactor = factorBody(single.body());
            assertEquals("draft", singleFactor.getString("status"));
            assertNotNull(singleFactor.getString("source"), "详情可含 source");
            assertEquals(404, get(port, "/api/factors/missing").statusCode());
            assertEquals(404, get(port, "/api/factors/missing/usage").statusCode());
            assertEquals(404, get(port, "/api/factors/fa/usage?version=999").statusCode(),
                "usage 指定不存在版本应 404");

            var usage0 = get(port, "/api/factors/fa/usage");
            assertEquals(200, usage0.statusCode(), usage0.body());
            var u0 = JsonUtils.parseObject(usage0.body());
            assertEquals("custom:fa@1", u0.getString("ref"));
            assertNotNull(u0.getArray("active"));
            assertNotNull(u0.getArray("historical"));
            assertTrue(u0.toMap().containsKey("lastUsedAt"));

            // 非法状态：draft 直接 publish/retire → 400。
            assertEquals(400, post(port, "/api/factors/fa/publish", "{}").statusCode());
            assertEquals(400, post(port, "/api/factors/fa/retire", "{}").statusCode());
            assertEquals(400, post(port, "/api/factors/fa/deprecate", "{}").statusCode());

            // 准备 validated（HTTP 契约聚焦生命周期；直接走 registry validate 后走 HTTP publish）
            assertTrue(registry.markValidated("fa", 1, "val-http").ok());
            // 畸形 JSON / 非整数 version → 400 且状态不变。
            var malformed = post(port, "/api/factors/fa/publish?version=1", "{bad");
            assertEquals(400, malformed.statusCode(), malformed.body());
            assertEquals(DslStatus.VALIDATED, registry.get("fa", 1).status(),
                "畸形 JSON 不得改变状态");
            var floatVersion = post(port, "/api/factors/fa/publish", "{\"version\":1.5}");
            assertEquals(400, floatVersion.statusCode(), floatVersion.body());
            assertEquals(DslStatus.VALIDATED, registry.get("fa", 1).status(),
                "version 1.5 不得被截断为 1 执行");
            var pub = post(port, "/api/factors/fa/publish?version=1", "{}");
            assertEquals(200, pub.statusCode(), pub.body());
            assertEquals("published", factorBody(pub.body()).getString("status"));

            // profile active 登记
            var pfa = post(port, "/api/factors/profiles",
                "{\"id\":\"pfa\",\"name\":\"pfa\",\"weights\":{\"custom:fa@1\":1}}");
            assertEquals(201, pfa.statusCode(), pfa.body());
            var usage1 = JsonUtils.parseObject(get(port, "/api/factors/fa/usage").body());
            var activeItems = usage1.getArray("active").toList();
            assertTrue(activeItems.stream().anyMatch(item -> item instanceof Map<?, ?> m
                    && "scoring-profile".equals(String.valueOf(m.get("kind")))
                    && "profile:pfa".equals(String.valueOf(m.get("ref")))),
                "profile create 应登记 active: " + activeItems);

            // deprecate/disable/restore 参数与状态
            assertEquals(400, post(port, "/api/factors/fa/deprecate",
                "{\"reason\":\"\"}").statusCode());
            var dep = post(port, "/api/factors/fa/deprecate",
                "{\"reason\":\"old version\"}");
            assertEquals(200, dep.statusCode(), dep.body());
            assertEquals("deprecated", factorBody(dep.body()).getString("status"));
            var dis = post(port, "/api/factors/fa/disable", "{}");
            assertEquals(200, dis.statusCode(), dis.body());
            assertEquals("disabled", factorBody(dis.body()).getString("status"));
            assertEquals(400, post(port, "/api/factors/fa/restore", "{}").statusCode());
            var res = post(port, "/api/factors/fa/restore", "{\"validationId\":\"reval-1\"}");
            assertEquals(200, res.statusCode(), res.body());
            assertEquals("published", factorBody(res.body()).getString("status"));

            // active 引用时 retire → 409 IN_USE
            assertTrue(post(port, "/api/factors/fa/deprecate",
                "{\"reason\":\"old again\"}").statusCode() == 200);
            var retireBusy = post(port, "/api/factors/fa/retire", "{}");
            assertEquals(409, retireBusy.statusCode(), retireBusy.body());
            assertTrue(retireBusy.body().contains("IN_USE"), retireBusy.body());

            // active 引用时删除 draft → 409 IN_USE；移除 profile 后可删除。
            var fdCreate = post(port, "/api/factors",
                "{\"id\":\"fd\",\"name\":\"fd\",\"description\":\"\","
                    + "\"source\":\"factor fd { value: close; }\",\"tags\":[],\"owner\":\"t\"}");
            assertTrue(fdCreate.statusCode() == 200 || fdCreate.statusCode() == 201,
                fdCreate.statusCode() + " " + fdCreate.body());
            assertEquals(201, post(port, "/api/factors/profiles",
                "{\"id\":\"pd\",\"name\":\"pd\",\"weights\":{\"custom:fd@1\":1}}").statusCode());
            var delBusy = delete(port, "/api/factors/fd/draft?version=1");
            assertEquals(409, delBusy.statusCode(), delBusy.body());
            assertTrue(delBusy.body().contains("IN_USE"), delBusy.body());
            assertEquals(200, delete(port, "/api/factors/profiles/pd").statusCode());
            var delOk = delete(port, "/api/factors/fd/draft?version=1");
            assertTrue(delOk.statusCode() == 200 || delOk.statusCode() == 204,
                delOk.statusCode() + " " + delOk.body());
            assertEquals("deleted", factorBody(get(port, "/api/factors/fd?version=1").body())
                .getString("status"));

            // 移除 fa 的 active 后可 retire。
            assertEquals(200, delete(port, "/api/factors/profiles/pfa").statusCode());
            var retired = post(port, "/api/factors/fa/retire", "{}");
            assertEquals(200, retired.statusCode(), retired.body());
            assertEquals("retired", factorBody(retired.body()).getString("status"));

            // purge preview/dryRun/执行
            var previewResp = get(port, "/api/factors/purge/preview");
            assertEquals(200, previewResp.statusCode(), previewResp.body());
            var preview = JsonUtils.parseObject(previewResp.body());
            var previewRefs = candidateRefs(preview);
            assertTrue(previewRefs.contains("custom:fa@1"), previewRefs.toString());
            assertTrue(previewRefs.contains("custom:fd@1"), previewRefs.toString());

            assertEquals(400, post(port, "/api/factors/purge", "{}").statusCode());
            assertEquals(400, post(port, "/api/factors/purge",
                "{\"dryRun\":\"true\"}").statusCode());
            var dryResp = post(port, "/api/factors/purge", "{\"dryRun\":true}");
            assertEquals(200, dryResp.statusCode(), dryResp.body());
            var dryBody = JsonUtils.parseObject(dryResp.body());
            assertEquals(previewRefs, candidateRefs(dryBody),
                "dryRun candidates 应与 preview 一致");
            assertEquals(DslStatus.RETIRED, registry.get("fa", 1).status(),
                "dryRun 不得改变状态");
            assertEquals(DslStatus.DELETED, registry.get("fd", 1).status());

            var purgeResp = post(port, "/api/factors/purge", "{\"dryRun\":false}");
            assertEquals(200, purgeResp.statusCode(), purgeResp.body());
            assertEquals(DslStatus.PURGED, registry.get("fa", 1).status(), purgeResp.body());
            assertEquals(DslStatus.PURGED, registry.get("fd", 1).status(), purgeResp.body());
            assertFalse(Files.exists(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("custom/fa/v1.json")));
            assertFalse(Files.exists(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("custom/fd/v1.json")));
            assertTrue(Files.isRegularFile(
                com.jujin.harness.kernel.DataLayout.factorsDir().resolve("tombstones.jsonl")));

            // purge 后 HTTP 详情不再含源码（或 404）。
            var purgedDetail = get(port, "/api/factors/fa?version=1");
            if (purgedDetail.statusCode() == 200) {
                var pf = factorBody(purgedDetail.body());
                String src = pf.getString("source");
                assertTrue(src == null || src.isBlank(),
                    "purge 后详情不得含源码: " + purgedDetail.body());
                if (pf.toMap().containsKey("source")) {
                    assertTrue(String.valueOf(pf.toMap().get("source")).isBlank(),
                        "purge 后详情 source 字段只能为空: " + purgedDetail.body());
                }
            } else {
                assertEquals(404, purgedDetail.statusCode(), purgedDetail.body());
            }

            // GC HTTP：dryRun 不改状态，false 按保留期 0 推进 draft/validated → deleted。
            var gcCreateD = post(port, "/api/factors",
                "{\"id\":\"gd\",\"name\":\"gd\",\"description\":\"\","
                    + "\"source\":\"factor gd { value: close; }\",\"tags\":[],\"owner\":\"t\"}");
            assertTrue(gcCreateD.statusCode() == 200 || gcCreateD.statusCode() == 201,
                gcCreateD.statusCode() + " " + gcCreateD.body());
            var gcCreateV = post(port, "/api/factors",
                "{\"id\":\"gv\",\"name\":\"gv\",\"description\":\"\","
                    + "\"source\":\"factor gv { value: close; }\",\"tags\":[],\"owner\":\"t\"}");
            assertTrue(gcCreateV.statusCode() == 200 || gcCreateV.statusCode() == 201,
                gcCreateV.statusCode() + " " + gcCreateV.body());
            assertTrue(registry.markValidated("gv", 1, "v-gv").ok());
            assertEquals(400, post(port, "/api/factors/gc", "{}").statusCode());
            assertEquals(400, post(port, "/api/factors/gc",
                "{\"dryRun\":1}").statusCode());
            var gcDry = post(port, "/api/factors/gc", "{\"dryRun\":true}");
            assertEquals(200, gcDry.statusCode(), gcDry.body());
            assertEquals(DslStatus.DRAFT, registry.get("gd", 1).status());
            assertEquals(DslStatus.VALIDATED, registry.get("gv", 1).status());
            var gcRun = post(port, "/api/factors/gc", "{\"dryRun\":false}");
            assertEquals(200, gcRun.statusCode(), gcRun.body());
            assertEquals(DslStatus.DELETED, registry.get("gd", 1).status(), gcRun.body());
            assertEquals(DslStatus.DELETED, registry.get("gv", 1).status(), gcRun.body());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
