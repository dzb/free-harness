package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.kernel.DbActivityGuard;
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

/** E5c-2 自定义面板治理：status.customPanels 与 POST /cleanup 契约。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class FactorPanelCleanupApiContractTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY", "factor.customPanel.maxBytes");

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

    private static HttpResponse<String> post(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
            .POST(HttpRequest.BodyPublishers.noBody()).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        assertNotNull(v, "缺少字段 " + key + " in " + m);
        return ((Number) v).longValue();
    }

    private static void awaitGuardFree() throws Exception {
        long end = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < end
            && (DbActivityGuard.isRunning() || DbActivityGuard.isCollecting())) {
            Thread.sleep(20);
        }
    }

    @Test
    void customPanelStatusAndCleanupApi(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var store = app.get(CustomFactorPanelStore.class);

            var key = new CustomFactorPanelStore.PanelKey(
                "custom:fa@1", 1, "src", 1, 1, "ph", "CN", "rev");
            Map<String, Double> payload = Map.of("c", 1.5);
            String[] dates = {"2026-12-01", "2026-12-02", "2026-12-03"};
            for (String d : dates) store.write(key, d, payload);
            var stats = store.stats();
            long one = num(stats, "bytes") / 3;
            assertTrue(one > 0);
            assertEquals(3L, num(stats, "files"));
            assertEquals(1L, num(stats, "keys"));

            var statusResp = get(port, "/api/admin/factor-panel/status");
            assertEquals(200, statusResp.statusCode(), statusResp.body());
            var status = JsonUtils.parseObject(statusResp.body());
            for (String existing : List.of("enabled", "version", "revision", "maxBytes",
                "lag", "dir", "files", "bytes", "firstDate", "lastDate", "stats")) {
                assertTrue(status.toMap().containsKey(existing),
                    "既有 status 字段缺失 " + existing + ": " + statusResp.body());
            }
            var custom = status.getObject("customPanels");
            assertNotNull(custom, "status 必须含 customPanels: " + statusResp.body());
            var cm = custom.toMap();
            assertEquals(String.valueOf(stats.get("root")), String.valueOf(cm.get("root")));
            assertEquals(num(stats, "files"), num(cm, "files"));
            assertEquals(num(stats, "keys"), num(cm, "keys"));
            assertEquals(num(stats, "bytes"), num(cm, "bytes"));
            assertEquals(stats.get("firstDate"), cm.get("firstDate"));
            assertEquals(stats.get("lastDate"), cm.get("lastDate"));

            // 缺省属性为负值时回落 512MB 默认。
            System.setProperty("factor.customPanel.maxBytes", "-5");
            var def = post(port, "/api/admin/factor-panel/cleanup");
            assertEquals(200, def.statusCode(), def.body());
            var defBody = JsonUtils.parseObject(def.body());
            assertEquals(512L * 1024 * 1024, defBody.getLong("maxBytes"),
                "负的 factor.customPanel.maxBytes 必须回落默认 512MB");
            assertEquals(0, defBody.getLong("removedFiles"));
            assertEquals(3L, num(store.stats(), "files"));

            // maxBytes=0 不按容量裁剪。
            var zero = post(port, "/api/admin/factor-panel/cleanup?maxBytes=0");
            assertEquals(200, zero.statusCode(), zero.body());
            var zeroBody = JsonUtils.parseObject(zero.body());
            assertEquals(0L, zeroBody.getLong("maxBytes"));
            assertEquals(0L, zeroBody.getLong("removedFiles"));
            assertEquals(one * 3, zeroBody.getLong("keptBytes"));
            assertEquals(3L, num(store.stats(), "files"));

            // 非法 maxBytes → 400。
            for (String bad : List.of("abc", "-1", "1.5", "")) {
                var resp = post(port, "/api/admin/factor-panel/cleanup?maxBytes=" + bad);
                assertEquals(400, resp.statusCode(), bad + " → " + resp.body());
                var err = JsonUtils.parseObject(resp.body());
                assertNotNull(err.getString("error"), resp.body());
            }

            // DbActivityGuard 运行中 → 409，且不删文件。
            awaitGuardFree();
            assertTrue(DbActivityGuard.begin(), "应能领取运行态互斥");
            try {
                var busy = post(port, "/api/admin/factor-panel/cleanup?maxBytes=0");
                assertEquals(409, busy.statusCode(), busy.body());
                assertNotNull(JsonUtils.parseObject(busy.body()).getString("error"));
                assertEquals(3L, num(store.stats(), "files"), "跳过时不得删除文件");
            } finally {
                DbActivityGuard.end();
            }

            // 裁剪到只留最新一天：maxBytes=one。
            var trimmed = post(port, "/api/admin/factor-panel/cleanup?maxBytes=" + one);
            assertEquals(200, trimmed.statusCode(), trimmed.body());
            var trimBody = JsonUtils.parseObject(trimmed.body());
            assertEquals(one, trimBody.getLong("maxBytes"));
            assertEquals(2, trimBody.getLong("removedFiles"));
            assertEquals(2, trimBody.getLong("prunedDates"));
            assertEquals(one, trimBody.getLong("keptBytes"));
            assertFalse(store.has(key, "2026-12-01"));
            assertFalse(store.has(key, "2026-12-02"));
            assertTrue(store.has(key, "2026-12-03"));

            var after = get(port, "/api/admin/factor-panel/status");
            assertEquals(200, after.statusCode(), after.body());
            var afterCustom = JsonUtils.parseObject(after.body()).getObject("customPanels");
            assertEquals(1L, afterCustom.getLong("files"));
            assertEquals(1L, afterCustom.getLong("keys"));
            assertEquals("2026-12-03", afterCustom.getString("firstDate"));
            assertEquals("2026-12-03", afterCustom.getString("lastDate"));

            // MaintenanceGuard active 时 cleanup → 409 且不删文件。
            assertFalse(com.jujin.harness.app.ops.MaintenanceGuard.active());
            assertTrue(com.jujin.harness.app.ops.MaintenanceGuard.enter("e5c2-test"));
            try {
                var maintResp = post(port, "/api/admin/factor-panel/cleanup?maxBytes=0");
                assertEquals(409, maintResp.statusCode(), maintResp.body());
                assertTrue(maintResp.body().contains("维护"), maintResp.body());
                assertTrue(store.has(key, "2026-12-03"), "维护中不得删除面板文件");
            } finally {
                com.jujin.harness.app.ops.MaintenanceGuard.exit();
            }
            assertFalse(com.jujin.harness.app.ops.MaintenanceGuard.active());

            // +1 按合法非负整数接受（200，maxBytes=1）；此时仅剩 D3 一个文件会被裁掉。
            var plus = post(port, "/api/admin/factor-panel/cleanup?maxBytes=+1");
            assertEquals(200, plus.statusCode(), plus.body());
            var plusBody = JsonUtils.parseObject(plus.body());
            assertEquals(1L, plusBody.getLong("maxBytes"));
            assertEquals(1L, plusBody.getLong("removedFiles"));
            assertEquals(0L, plusBody.getLong("keptBytes"));
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
