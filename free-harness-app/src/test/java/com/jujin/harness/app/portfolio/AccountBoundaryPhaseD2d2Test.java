package com.jujin.harness.app.portfolio;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatMessage;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.market.store.AccountStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.math.BigDecimal;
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
 * D2d-2 账户边界 characterization：
 * ChatSessionStore 的账户维度、HTTP 会话/导出/目标/通知/审批/状态的跨账户拒绝、
 * AccountStore 数据隔离，以及明确为 user 级共享的资源。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AccountBoundaryPhaseD2d2Test {

    private static final String USER = "local";

    // ── ChatSessionStore 单元 ─────────────────────────────────

    @Test
    void sessionStoreScopesCurrentAndUseSessionByAccount() {
        var sessions = new ChatSessionStore(false);
        String sidA = sessions.createSession(USER, "A");
        String sidB = sessions.createSession(USER, "B");

        assertEquals(sidA, sessions.currentSessionId(USER, "A"));
        assertEquals(sidB, sessions.currentSessionId(USER, "B"));
        assertNotEquals(sessions.currentSessionId(USER, "A"),
            sessions.currentSessionId(USER, "B"));
        assertEquals("A", sessions.sessionAccount(sidA));
        assertEquals("B", sessions.sessionAccount(sidB));

        assertNull(sessions.useSession(USER, "A", sidB), "跨 account 切会话必须拒绝");
        assertEquals(sidB, sessions.useSession(USER, "B", sidB));

        sessions.addMessageWithResult(sidA, ChatMessage.user("alpha-needle"));
        sessions.addMessageWithResult(sidB, ChatMessage.user("beta-needle"));
        var hitsA = sessions.search(USER, "A", "needle", 10);
        var hitsB = sessions.search(USER, "B", "needle", 10);
        assertEquals(1, hitsA.size());
        assertEquals(sidA, hitsA.get(0).sessionId());
        assertEquals(1, hitsB.size());
        assertEquals(sidB, hitsB.get(0).sessionId());

        assertTrue(sessions.rename(USER, sidA, "A-标题"));
        assertFalse(sessions.rename("other-user", sidA, "越界"), "跨用户 rename 必须拒绝");
        assertEquals("A-标题", sessions.getUserSessions(USER, "A").stream()
            .filter(x -> x.sessionId().equals(sidA)).findFirst().orElseThrow().title());
    }

    // ── 容器级 HTTP / 数据隔离 ────────────────────────────────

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
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n"
                + "{\"code\":\"000001\",\"name\":\"平安银行\",\"market\":\"CN\","
                + "\"exchange\":\"SZSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
        return com.jujin.freeway.boot.FreewayApp.create(
                new com.jujin.harness.app.AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new PortfolioModule(),
                new com.jujin.harness.app.ops.OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())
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
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> put(int port, String path, String json) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(json)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void httpAndStorageRespectAccountBoundary(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        AccountStore accounts = null;
        try {
            app = startApp(dir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(AccountStore.class);
            var chat = app.get(ChatAgent.class);
            var sessions = app.get(ChatSessionStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var accA = accounts.createAccount("A", "value", new BigDecimal("10000"));
            var accB = accounts.createAccount("B", "momentum", new BigDecimal("20000"));
            String a = accA.id();
            String b = accB.id();
            assertNotEquals(a, b);

            String sidA = chat.createSession(USER, a);
            String sidB = chat.createSession(USER, b);
            sessions.addMessageWithResult(sidA, ChatMessage.user("alpha-needle"));
            sessions.addMessageWithResult(sidB, ChatMessage.user("beta-needle"));

            // 自选/持仓/现金按账户隔离
            accounts.watchlistAdd(a, List.of("600519"));
            accounts.watchlistAdd(b, List.of("000001"));
            accounts.recordTradeTx(a, new AccountStore.TradeRow("2026-12-01", "600519", "贵州茅台",
                    "BUY", 0, new BigDecimal("1500"), 100, BigDecimal.ZERO, "A买入"),
                List.of(new AccountStore.Lot(1, "600519", "贵州茅台", 100,
                    new BigDecimal("1500"))), new BigDecimal("9000"));
            accounts.recordTradeTx(b, new AccountStore.TradeRow("2026-12-01", "000001", "平安银行",
                    "BUY", 0, new BigDecimal("10"), 200, BigDecimal.ZERO, "B买入"),
                List.of(new AccountStore.Lot(2, "000001", "平安银行", 200,
                    new BigDecimal("10"))), new BigDecimal("18000"));

            assertEquals(List.of("600519"), List.copyOf(accounts.watchlist(a)));
            assertEquals(List.of("000001"), List.copyOf(accounts.watchlist(b)));
            assertEquals(1, accounts.holdings(a).size());
            assertEquals(1, accounts.holdings(b).size());
            assertEquals("600519", accounts.holdings(a).get(0).code());
            assertEquals("000001", accounts.holdings(b).get(0).code());
            assertEquals(0, accounts.cashOf(a).compareTo(new BigDecimal("9000")));
            assertEquals(0, accounts.cashOf(b).compareTo(new BigDecimal("18000")));
            assertEquals(1, accounts.trades(a, 10).size());
            assertEquals(1, accounts.trades(b, 10).size());

            // 更新/删除不串
            accounts.updateAccount(a, "A-改名", "garp");
            assertEquals("A-改名", accounts.account(a).name());
            assertEquals("B", accounts.account(b).name());
            var c = accounts.createAccount("C", "value", new BigDecimal("1"));
            accounts.deleteAccount(c.id());
            assertNull(accounts.account(c.id()));
            assertEquals("A-改名", accounts.account(a).name());
            assertEquals("B", accounts.account(b).name());

            // HTTP 跨账户：history/rename/export/goals/notices/approvals/status 均 404
            String q = "&userId=" + USER + "&accountId=";
            assertEquals(404, get(port, "/api/chat/history?sessionId=" + sidA + q + b)
                .statusCode(), "history 跨账户");
            assertEquals(200, get(port, "/api/chat/history?sessionId=" + sidA + q + a)
                .statusCode());
            assertEquals(404, post(port, "/api/chat/session/rename?sessionId=" + sidA
                + "&title=x" + q + b).statusCode(), "rename 跨账户");
            assertEquals(200, post(port, "/api/chat/session/rename?sessionId=" + sidA
                + "&title=A标题" + q + a).statusCode());
            assertEquals(404, get(port, "/api/export/chat?sessionId=" + sidA + q + b)
                .statusCode(), "export 跨账户");
            assertEquals(200, get(port, "/api/export/chat?sessionId=" + sidA + q + a)
                .statusCode());
            assertEquals(404, get(port, "/api/goals?sessionId=" + sidA + q + b)
                .statusCode(), "goals 跨账户");
            assertEquals(200, get(port, "/api/goals?sessionId=" + sidA + q + a)
                .statusCode());
            assertEquals(404, get(port, "/api/program/notices?sessionId=" + sidA + q + b)
                .statusCode(), "notices 跨账户");
            assertEquals(200, get(port, "/api/program/notices?sessionId=" + sidA + q + a)
                .statusCode());
            assertEquals(404, get(port, "/api/chat/hitl/pending?sessionId=" + sidA + q + b)
                .statusCode(), "approvals 跨账户");
            assertEquals(200, get(port, "/api/chat/hitl/pending?sessionId=" + sidA + q + a)
                .statusCode());
            assertEquals(404, get(port, "/api/chat/status?sessionId=" + sidA + q + b)
                .statusCode(), "status 跨账户");
            assertEquals(200, get(port, "/api/chat/status?sessionId=" + sidA + q + a)
                .statusCode());

            // 搜索按账户
            var hitsA = get(port, "/api/chat/search?q=alpha-needle" + q + a).body();
            assertTrue(hitsA.contains("alpha-needle") || hitsA.contains(sidA), hitsA);
            assertFalse(hitsA.contains("beta-needle"), "A 搜索不得返回 B 的消息: " + hitsA);
            var hitsB = get(port, "/api/chat/search?q=beta-needle" + q + b).body();
            assertTrue(hitsB.contains("beta-needle") || hitsB.contains(sidB), hitsB);
            assertFalse(hitsB.contains("alpha-needle"), hitsB);

            // 自选/组合 HTTP 数据不互读
            var wlA = JsonUtils.parseObject(get(port, "/api/watchlist/CN?account=" + a).body());
            var wlB = JsonUtils.parseObject(get(port, "/api/watchlist/CN?account=" + b).body());
            assertEquals(List.of("600519"), wlA.getArray("stocks").toList());
            assertEquals(List.of("000001"), wlB.getArray("stocks").toList());

            var pfA = get(port, "/api/portfolio?account=" + a).body();
            var pfB = get(port, "/api/portfolio?account=" + b).body();
            assertTrue(pfA.contains("600519") && !pfA.contains("000001"), pfA);
            assertTrue(pfB.contains("000001") && !pfB.contains("600519"), pfB);

            // 工具面：portfolio_risk 显式 account 参数不串
            var ability = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .all().stream()
                .filter(x -> x instanceof com.jujin.harness.market.ability.PortfolioAbility)
                .map(x -> (com.jujin.harness.market.ability.PortfolioAbility) x)
                .findFirst().orElseThrow();
            var risk = ability.tools(Ability.Bindings.of(Map.of("account", a))).stream()
                .filter(t -> t.name().equals("portfolio_risk")).findFirst().orElseThrow();
            String outA = risk.execute(JsonUtils.parseObject("{\"account\":\"" + a + "\"}"));
            String outB = risk.execute(JsonUtils.parseObject("{\"account\":\"" + b + "\"}"));
            assertTrue(outA.contains("600519") && !outA.contains("000001"), outA);
            assertTrue(outB.contains("000001") && !outB.contains("600519"), outB);

            // user 级共享：profile 与公共行情不按账户隔离
            assertEquals(200, put(port, "/api/profile", "{\"userId\":\"" + USER + "\"}")
                .statusCode(), "创建 user 级 profile");
            assertEquals(200, get(port, "/api/profile?userId=" + USER).statusCode(),
                "profile 是 user 级共享（无 account 维度）");
            assertEquals(404, get(port, "/api/profile?userId=other-user").statusCode(),
                "profile 按 userId 隔离，不是账户数据");
            // 公共股票索引/行情身份是平台级共享数据；不走网络报价，保持测试 hermetic。
            assertNotNull(app.get(com.jujin.harness.market.service.StockInfoIndex.class)
                .getIdentity("600519"), "公共股票索引不按账户隔离");

            // 会话 bean 的当前会话仍按账户区分
            assertEquals(sidA, sessions.currentSessionId(USER, a));
            assertEquals(sidB, sessions.currentSessionId(USER, b));
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
