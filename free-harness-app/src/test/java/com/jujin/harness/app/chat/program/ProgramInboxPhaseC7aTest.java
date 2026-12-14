package com.jujin.harness.app.chat.program;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.app.ChatAuthFilter;
import com.jujin.harness.app.chat.ChatAgent;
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
 * C7a 补充契约（ProgramNoticeTest/ProgramInboxStoreTest/AgentAppSmoke 之外的边界）：
 * TTL 边界、merge key 含 source、不同 key 分离、50 上限跨 reload、markRead 落盘失败回滚、
 * 非法 id/内存模式、ChatAuthFilter 边界、容器级 GET/POST/DELETE 归属与幂等、clearSession 级联、工具面 81。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProgramInboxPhaseC7aTest {

    @TempDir
    Path dir;

    private ProgramInboxStore store() { return new ProgramInboxStore(dir); }

    private static ProgramNotice n(String sid, ProgramSource source, String task,
                                   ProgramNotice.Status status, String title,
                                   long createdAt, long readAt) {
        return new ProgramNotice("pn-" + source.wire() + "-" + task, sid, source, task,
            status, title, "摘要", createdAt, readAt);
    }

    // ── 模型 / 合并 ─────────────────────────────────────────────

    @Test
    void mergeKeyIncludesSourceAndDifferentKeysStaySeparate() {
        var s = store();
        long now = System.currentTimeMillis();
        var loop = s.record("s1", n("s1", ProgramSource.LOOP, "t1",
            ProgramNotice.Status.SUCCESS, "loop", now, 0)).notice();
        var goal = s.record("s1", n("s1", ProgramSource.GOAL, "t1",
            ProgramNotice.Status.SUCCESS, "goal", now + 1, 0)).notice();
        var otherTask = s.record("s1", n("s1", ProgramSource.LOOP, "t2",
            ProgramNotice.Status.SUCCESS, "loop2", now + 2, 0)).notice();

        assertEquals(3, s.list("s1", false).size(), "不同 source/taskId 不得合并");
        assertNotEquals(loop.id(), goal.id());
        assertNotEquals(loop.id(), otherTask.id());
        assertEquals("loop:t1", loop.mergeKey());
    }

    @Test
    void mergeKeepsReadOnlyWhenEverythingIdentical() {
        var s = store();
        long now = System.currentTimeMillis();
        var first = s.record("s1", n("s1", ProgramSource.SUBAGENT, "sub_1",
            ProgramNotice.Status.SUCCESS, "完成", now, 0)).notice();
        assertTrue(s.markRead("s1", first.id()));
        long readAt = s.list("s1", false).get(0).readAt();
        assertTrue(readAt > 0);

        // 内容完全相同但带了不同 createdAt/id/readAt：仍保留旧 id、createdAt 与已读
        var again = s.record("s1", new ProgramNotice("other-id", "s1",
            ProgramSource.SUBAGENT, "sub_1", ProgramNotice.Status.SUCCESS,
            "完成", "摘要", now + 999, 0)).notice();
        assertEquals(first.id(), again.id());
        assertEquals(first.createdAt(), again.createdAt());
        assertEquals(readAt, again.readAt(), "完全相同必须保持已读");
        assertFalse(again.unread());
    }

    @Test
    void capAndTtlBoundariesSurviveReload() {
        var s = store();
        long now = System.currentTimeMillis();
        // createdAt 乱序插入，强制按时间淘汰最旧
        for (int i = 0; i < 55; i++) {
            long t = now - (55 - i) * 1_000L;   // 越早插入越旧
            assertTrue(s.record("s1", n("s1", ProgramSource.LOOP, "t" + i,
                ProgramNotice.Status.SUCCESS, "T" + i, t, 0)).ok());
        }
        assertEquals(ProgramInboxStore.MAX_PER_SESSION, s.list("s1", false).size());
        assertFalse(s.list("s1", false).stream().anyMatch(x -> x.title().equals("T0")));

        var reloaded = store();
        assertEquals(ProgramInboxStore.MAX_PER_SESSION, reloaded.list("s1", false).size(),
            "reload 后仍受 50 条上限约束");

        // TTL 边界用独立会话，避免被 50 条上限先行淘汰
        var ttlSid = "ttl";
        long base = System.currentTimeMillis();
        long edge = base - ProgramInboxStore.TTL_MS + 60_000;
        ttlStore(ttlSid, edge, "EDGE");
        assertTrue(store().list(ttlSid, false).stream()
            .anyMatch(x -> x.title().equals("EDGE")), "未满 7 天应保留");
        ttlStore(ttlSid, base - ProgramInboxStore.TTL_MS - 60_000, "OLD");
        assertFalse(store().list(ttlSid, false).stream()
            .anyMatch(x -> x.title().equals("OLD")), "超过 7 天必须清理");
    }

    private void ttlStore(String sid, long createdAt, String title) {
        store().record(sid, n(sid, ProgramSource.LOOP, title.toLowerCase(),
            ProgramNotice.Status.SUCCESS, title, createdAt, 0));
    }

    @Test
    void markReadSaveFailureRollsBackCache() throws Exception {
        var s = store();
        var notice = s.record("s1", n("s1", ProgramSource.LOOP, "t1",
            ProgramNotice.Status.SUCCESS, "A", System.currentTimeMillis(), 0)).notice();
        // 让下一次 AtomicWrite 的 tmp 路径成为目录 → 落盘失败
        Path tmp = dir.resolve("s1.json.tmp");
        Files.createDirectory(tmp);
        try {
            assertFalse(s.markRead("s1", notice.id()), "落盘失败必须返回 false");
            assertEquals(1, s.unread("s1"), "失败不得更新缓存");
            assertEquals(0, s.markAllRead("s1"), "全部已读失败也不得更新缓存");
            assertEquals(1, s.unread("s1"));
        } finally {
            Files.deleteIfExists(tmp);
        }
        assertTrue(s.markRead("s1", notice.id()), "恢复可写后应成功");
        assertEquals(0, s.unread("s1"));
    }

    @Test
    void invalidIdsAndMemoryMode() {
        var memory = new ProgramInboxStore();
        assertTrue(memory.list("../escape", false).isEmpty());
        assertTrue(memory.list(null, false).isEmpty());
        assertFalse(memory.record("bad id", n("bad id", ProgramSource.LOOP, "t",
            ProgramNotice.Status.SUCCESS, "x", 1L, 0)).ok());
        assertFalse(memory.record("s1", n("s2", ProgramSource.LOOP, "t",
            ProgramNotice.Status.SUCCESS, "x", 1L, 0)).ok());
        assertFalse(memory.clear("bad/id"));
        assertFalse(memory.markRead("s1", " "));
        assertFalse(memory.markRead("s1", "missing"));
        assertEquals(0, memory.markAllRead("s1"));

        assertTrue(memory.record("s1", n("s1", ProgramSource.LOOP, "t",
            ProgramNotice.Status.SUCCESS, "x", System.currentTimeMillis(), 0)).ok());
        assertTrue(memory.clear("s1"));
        assertFalse(memory.clear("s1"));
        assertTrue(memory.list("s1", false).isEmpty());
    }

    // ── ChatAuthFilter ─────────────────────────────────────────

    @Test
    void authFilterCoversProgramButNotLookalikes() throws Exception {
        var method = ChatAuthFilter.class.getDeclaredMethod("isChatPath", String.class);
        method.setAccessible(true);
        assertTrue((boolean) method.invoke(null, "/api/program"));
        assertTrue((boolean) method.invoke(null, "/api/program/notices"));
        assertTrue((boolean) method.invoke(null, "/api/program/notices/read"));
        assertTrue((boolean) method.invoke(null, "/api/%70rogram/notices"), "编码段不能绕过");
        assertTrue((boolean) method.invoke(null, "/api/program?x=1"));
        assertFalse((boolean) method.invoke(null, "/api/programmatic"));
        assertFalse((boolean) method.invoke(null, "/api/programmatic/notices"));
        assertFalse((boolean) method.invoke(null, "/api/chatty"));
        assertFalse((boolean) method.invoke(null, "/api/%70rogrammatic"));
        assertFalse((boolean) method.invoke(null, new Object[]{null}));
    }

    // ── 容器级 HTTP + clearSession 级联 ─────────────────────────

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

    private static HttpResponse<String> send(int port, String method, String path,
                                             String json) throws Exception {
        var builder = HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + port + path));
        if (json != null) builder.header("Content-Type", "application/json");
        builder.method(method, json == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(json));
        return HttpClient.newHttpClient().send(builder.build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void httpContractOwnershipIdempotencyAndClearCascade(@TempDir Path dataDir) throws Exception {
        var previous = sandbox(dataDir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dataDir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            var created = JsonUtils.parseObject(send(port, "POST",
                "/api/chat/session/new?userId=local&accountId=default", "{}").body());
            String sid = created.getString("sessionId");
            assertNotNull(sid);

            var inbox = app.get(ProgramInboxStore.class);
            long now = System.currentTimeMillis();
            inbox.record(sid, n(sid, ProgramSource.LOOP, "t1",
                ProgramNotice.Status.SUCCESS, "完成一", now - 10, 0));
            inbox.record(sid, n(sid, ProgramSource.SUBAGENT, "t2",
                ProgramNotice.Status.FAILED, "失败二", now, 0));

            var get = send(port, "GET", "/api/program/notices?sessionId=" + sid
                + "&userId=local&accountId=default", null);
            assertEquals(200, get.statusCode(), get.body());
            var view = JsonUtils.parseObject(get.body());
            assertEquals(2, view.getInt("unread"), get.body());
            assertEquals(2, view.getArray("notices").size(), get.body());

            var unreadOnly = JsonUtils.parseObject(send(port, "GET",
                "/api/program/notices?sessionId=" + sid
                    + "&userId=local&accountId=default&unreadOnly=true", null).body());
            assertEquals(2, unreadOnly.getArray("notices").size());

            String firstId = view.getArray("notices").getObject(0).getString("id");
            var read = send(port, "POST", "/api/program/notices/read",
                "{\"sessionId\":\"" + sid + "\",\"noticeId\":\"" + firstId
                    + "\",\"userId\":\"local\",\"accountId\":\"default\"}");
            assertEquals(200, read.statusCode(), read.body());
            assertEquals(1, JsonUtils.parseObject(read.body()).getInt("updated"));
            var readAgain = send(port, "POST", "/api/program/notices/read",
                "{\"sessionId\":\"" + sid + "\",\"noticeId\":\"" + firstId
                    + "\",\"userId\":\"local\",\"accountId\":\"default\"}");
            assertEquals(0, JsonUtils.parseObject(readAgain.body()).getInt("updated"),
                "重复标记必须幂等 0");

            // 归属：跨用户 / 跨账户 / 未知会话 → 404
            assertEquals(404, send(port, "GET", "/api/program/notices?sessionId=" + sid
                + "&userId=other&accountId=default", null).statusCode());
            assertEquals(404, send(port, "GET", "/api/program/notices?sessionId=" + sid
                + "&userId=local&accountId=other", null).statusCode());
            assertEquals(404, send(port, "GET",
                "/api/program/notices?sessionId=sess_unknown&userId=local&accountId=default",
                null).statusCode());
            assertEquals(400, send(port, "GET",
                "/api/program/notices?sessionId=../escape&userId=local&accountId=default",
                null).statusCode());

            // 全部已读 + 二次幂等
            var allRead = send(port, "POST", "/api/program/notices/read",
                "{\"sessionId\":\"" + sid + "\",\"userId\":\"local\",\"accountId\":\"default\"}");
            assertEquals(1, JsonUtils.parseObject(allRead.body()).getInt("updated"));
            var allReadAgain = send(port, "POST", "/api/program/notices/read",
                "{\"sessionId\":\"" + sid + "\",\"userId\":\"local\",\"accountId\":\"default\"}");
            assertEquals(0, JsonUtils.parseObject(allReadAgain.body()).getInt("updated"));

            // clearSession 级联：删会话后收件箱为空、文件被删
            var clearSession = send(port, "DELETE", "/api/chat/session?sessionId=" + sid
                + "&userId=local&accountId=default", null);
            assertEquals(200, clearSession.statusCode(), clearSession.body());
            assertTrue(inbox.list(sid, false).isEmpty(), "clearSession 必须级联清空收件箱");
            assertEquals(404, send(port, "GET", "/api/program/notices?sessionId=" + sid
                + "&userId=local&accountId=default", null).statusCode(),
                "会话删除后通知接口必须 404");

            // 工具面仍 81
            var abilities = app.get(AbilityRegistry.class);
            var face = abilities.resolve(ChatAgent.SPEC, Ability.Bindings.of(Map.of(
                "sessionId", sid, "account", "default")));
            assertEquals(89, face.tools().size(), "C7a 基线工具面（E1 后为 85）");
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    /** DELETE 契约：根据 C7a 方案 cleared 是数字；先单独成例，失败时定位清晰。 */
    @Test
    void deleteReturnsClearedCountPerContract(@TempDir Path dataDir) throws Exception {
        var previous = sandbox(dataDir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dataDir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            String sid = JsonUtils.parseObject(send(port, "POST",
                "/api/chat/session/new?userId=local&accountId=default", "{}").body())
                .getString("sessionId");
            var inbox = app.get(ProgramInboxStore.class);
            long now = System.currentTimeMillis();
            inbox.record(sid, n(sid, ProgramSource.LOOP, "a",
                ProgramNotice.Status.SUCCESS, "A", now - 1, 0));
            inbox.record(sid, n(sid, ProgramSource.LOOP, "b",
                ProgramNotice.Status.SUCCESS, "B", now, 0));

            var del = send(port, "DELETE", "/api/program/notices?sessionId=" + sid
                + "&userId=local&accountId=default", null);
            assertEquals(200, del.statusCode(), del.body());
            var cleared = JsonUtils.parseObject(del.body()).get("cleared");
            assertTrue(cleared instanceof Number,
                "C7a 方案要求 cleared 为清除条数，实际: " + del.body());
            assertEquals(2, ((Number) cleared).intValue());

            var again = send(port, "DELETE", "/api/program/notices?sessionId=" + sid
                + "&userId=local&accountId=default", null);
            assertEquals(200, again.statusCode());
            assertEquals(0, ((Number) JsonUtils.parseObject(again.body()).get("cleared"))
                .intValue(), "二次清理必须为 0");
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }
}
