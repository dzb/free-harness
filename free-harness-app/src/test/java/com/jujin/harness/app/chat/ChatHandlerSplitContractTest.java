package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B4 拆分契约：
 * 1) 所有 chat Route 的 handler 都是新分组类、无旧 ChatHandlers；
 * 2) 发送流事件顺序 start → error(busy) → done，且初始流不额外 reset；
 * 3) 审批流仍 reset → start → error → done。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ChatHandlerSplitContractTest {

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

    private static Map<String, String> sandbox(Path dir, boolean llm) {
        var previous = new LinkedHashMap<String, String>();
        for (String key : MANAGED) previous.put(key, System.getProperty(key));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        if (llm) System.setProperty("LLM_API_KEY", "sk-test");
        return previous;
    }

    private static void restore(Map<String, String> previous) {
        for (var entry : previous.entrySet()) {
            if (entry.getValue() == null) System.clearProperty(entry.getKey());
            else System.setProperty(entry.getKey(), entry.getValue());
        }
    }

    @Test
    void allChatRoutesUseNewSplitHandlersAndOldClassIsGone(@TempDir Path dir) {
        var previous = sandbox(dir, false);
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try (var c = Freeway.create(
                new com.jujin.harness.app.AppModule(),
                new ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(),
                new com.jujin.harness.app.ops.OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())) {
            appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = c.get(com.jujin.harness.market.store.AccountStore.class);

            var chatRoutes = c.extension(Route.class).all().stream()
                .filter(r -> r.path().equals("/api/chat") || r.path().startsWith("/api/chat/"))
                .toList();
            assertFalse(chatRoutes.isEmpty());

            var outerClasses = new java.util.HashSet<String>();
            for (Route route : chatRoutes) {
                assertNotNull(route.handler(), route.method() + " " + route.path());
                Class<?> type = route.handler() instanceof com.jujin.freeway.http.route.PendingHandler p
                    ? p.handlerType() : route.handler().getClass();
                String name = type.getName();
                assertTrue(name.startsWith("com.jujin.harness.app.chat.handler."),
                    "chat 路由必须指向新 handler 包: " + name);
                assertFalse(name.contains("ChatHandlers"),
                    "不得再引用旧 ChatHandlers: " + name);
                outerClasses.add(type.getEnclosingClass().getSimpleName());
            }
            assertEquals(Set.of("ChatSendHandlers", "ChatHistoryHandlers", "ChatSessionHandlers",
                    "ChatRunHandlers", "ChatApprovalHandlers", "ChatAttachmentHandlers",
                    "ChatDiagnosisHandlers"), outerClasses);

            assertThrows(ClassNotFoundException.class,
                () -> Class.forName("com.jujin.harness.app.chat.handler.ChatHandlers"),
                "旧 ChatHandlers 必须已删除");
        } finally {
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void sendStreamStartsThenBusyErrorThenDoneWithoutReset(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir, true);
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        com.jujin.freeway.boot.AppRuntime app = null;
        try {
            app = startApp(dir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = port(app);
            String sid = newSession(port);
            var chat = app.get(ChatAgent.class);
            var held = chat.coordinator().tryAcquire(sid);
            assertNotNull(held);
            try {
                var body = post(port, "/api/chat/stream", "{\"userId\":\"local\","
                    + "\"accountId\":\"default\",\"sessionId\":\"" + sid
                    + "\",\"message\":\"hi\"}");
                var events = sseEvents(body);
                assertFalse(events.isEmpty(), body);
                assertEquals("system.start", events.get(0).get("event"),
                    "初始对话流不得额外 reset，第一个事件必须是 start");
                assertTrue(events.stream().noneMatch(e -> "system.reset".equals(e.get("event"))),
                    "ChatSendHandlers 初始流不 reset");
                assertTrue(events.stream().anyMatch(e -> "run.error".equals(e.get("event"))
                    && "busy".equals(payload(e).get("condition"))), body);
                assertEquals("system.done", events.get(events.size() - 1).get("event"));
                var runIds = events.stream()
                    .map(e -> String.valueOf(e.get("runId"))).distinct().toList();
                assertEquals(1, runIds.size(), "同一条流内 runId 必须稳定: " + runIds);
                assertTrue(runIds.get(0).startsWith("run_"), runIds.get(0));
            } finally {
                held.close();
            }
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    @Test
    void approvalStreamResetsThenStartsAndFinishes(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir, true);
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        com.jujin.freeway.boot.AppRuntime app = null;
        try {
            app = startApp(dir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = port(app);
            String sid = newSession(port);

            var body = post(port, "/api/chat/hitl/respond?stream=1",
                "{\"toolCallId\":\"missing\",\"decision\":\"approve\",\"sessionId\":\""
                    + sid + "\",\"userId\":\"local\",\"accountId\":\"default\"}");
            var events = sseEvents(body);
            assertTrue(events.size() >= 4, body);
            assertEquals("system.reset", events.get(0).get("event"),
                "审批流必须先 reset 再 start");
            assertEquals("system.start", events.get(1).get("event"));
            assertTrue(events.stream().anyMatch(e -> "run.error".equals(e.get("event"))
                && payload(e).get("message") != null), body);
            assertEquals("system.done", events.get(events.size() - 1).get("event"));
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    // ── helpers ─────────────────────────────────────────────────────

    private static com.jujin.freeway.boot.AppRuntime startApp(Path dir) throws Exception {
        Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
        Files.createDirectories(cacheDir);
        Files.writeString(cacheDir.resolve("stocks.jsonl"),
            "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
        return com.jujin.freeway.boot.FreewayApp.create(
                new com.jujin.harness.app.AppModule(),
                new ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(),
                new com.jujin.harness.app.ops.OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())
            .config(com.jujin.harness.app.AppConfigLoader.load(
                com.jujin.harness.app.AgentApp.class.getClassLoader()))
            .autoDiscovery(false)
            .start();
    }

    private static int port(com.jujin.freeway.boot.AppRuntime app) {
        return app.get(com.jujin.freeway.http.HttpServer.class).port();
    }

    private static String newSession(int port) throws Exception {
        var body = post(port, "/api/chat/session/new?userId=local&accountId=default", "{}");
        var o = JsonUtils.parseObject(body);
        assertNotNull(o, body);
        String sid = o.getString("sessionId");
        assertNotNull(sid, body);
        return sid;
    }

    private static String post(int port, String path, String json) throws Exception {
        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    private static List<Map<String, Object>> sseEvents(String body) {
        var out = new ArrayList<Map<String, Object>>();
        for (String raw : body.split("\n")) {
            String line = raw.strip();
            if (line.startsWith("data:")) line = line.substring(5).strip();
            if (!line.startsWith("{")) continue;
            var o = JsonUtils.parseObject(line);
            if (o != null && o.getString("event") != null) out.add(o.toMap());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payload(Map<String, Object> event) {
        var p = event.get("payload");
        return p instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

}
