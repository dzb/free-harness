package com.jujin.harness.app.portfolio;

import com.jujin.freeway.commons.json.JsonUtils;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A10 账户/组合 HTTP 输入校验与鉴权契约。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AccountPortfolioA10ApiTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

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

    @Test
    void accountAndPortfolioHttpValidationContract() throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp();
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            // loopback 仍免 token。
            assertEquals(200, get(port, "/api/accounts").statusCode());

            // POST /api/accounts 非法输入均 400。
            for (String bad : List.of(
                    "{bad",
                    "{\"name\":\"bad1\",\"initialCash\":-5}",
                    "{\"name\":\"bad2\",\"initialCash\":0}",
                    "{\"name\":\"bad3\",\"initialCash\":0.001}",
                    "{\"name\":\"bad4\",\"initialCash\":1000000000000.01}",
                    "{\"name\":\"bad5\",\"initialCash\":\"abc\"}",
                    "{\"name\":\"bad6\",\"investStyle\":\"unknown-style\",\"initialCash\":1000}",
                    "{\"initialCash\":1000}")) {
                var r = post(port, "/api/accounts", bad);
                assertEquals(400, r.statusCode(), "非法账户创建应 400: " + bad + " -> " + r.body());
            }
            for (String name : List.of("bad1", "bad2", "bad3", "bad4", "bad5", "bad6")) {
                assertEquals(404, get(port, "/api/accounts/" + name).statusCode(),
                    "非法请求不得落盘账户: " + name);
            }

            // DELETE 不存在 → 404。
            assertEquals(404, delete(port, "/api/accounts/no-such-account").statusCode());

            // 合法创建仍工作，并用于验证编码空格路径不误删 default。
            var created = post(port, "/api/accounts",
                "{\"name\":\"ok-acct\",\"investStyle\":\"value\",\"initialCash\":1000.50}");
            assertEquals(200, created.statusCode(), created.body());

            var defBefore = get(port, "/api/accounts/default");
            assertEquals(200, defBefore.statusCode(), defBefore.body());
            String defName = JsonUtils.parseObject(defBefore.body()).getString("name");
            assertNotNull(defName);

            // /api/portfolio/execute 非法 code →400（LLM 已配置，先过 requireLlm）。
            assertEquals(400, post(port, "/api/portfolio/execute?code=bad%21%21", "").statusCode(),
                "非法股票代码应 400");
            assertEquals(400, post(port, "/api/portfolio/execute?code=", "").statusCode(),
                "缺 code 应 400");

            // %20default%20 不得被解析/规范化成 default 去读取/改名/删除。
            var encGet = get(port, "/api/accounts/%20default%20");
            var encPut = put(port, "/api/accounts/%20default%20", "{\"name\":\"HACKED\"}");
            var encDel = delete(port, "/api/accounts/%20default%20");
            int gCode = encGet.statusCode();
            int pCode = encPut.statusCode();
            int dCode = encDel.statusCode();
            var defAfter = get(port, "/api/accounts/default");
            String statuses = "GET=" + gCode + " PUT=" + pCode + " DELETE=" + dCode;
            assertEquals(200, defAfter.statusCode(), "default 不得被 encoded 路径误删（"
                + statuses + "）: " + defAfter.body());
            assertEquals(defName, JsonUtils.parseObject(defAfter.body()).getString("name"),
                "default 不得被 encoded 路径误改名（" + statuses + "）");
            assertTrue(gCode == 404 && pCode == 404 && dCode == 404,
                "encoded default 不应命中 default（" + statuses + "）: get=" + encGet.body()
                    + " put=" + encPut.body() + " del=" + encDel.body());

        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
