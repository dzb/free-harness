package com.jujin.harness.app.ops;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.market.Market;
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

/**
 * D2a-1 补充契约（ToolDefGovernanceTest 之外）：
 * build 后不可变/旧校验、显式 TRADE/degraded、0/负边界、fromRawSchema 默认；
 * /api/tools 旧字段不变 + 新字段值；chat 81 全部有分类及 heavy/network 名单；
 * readOnly/alwaysAsk 权限语义未变。
 */
class ToolGovernancePhaseD2aTest {

    private static ToolDef.Builder base(String name) {
        return ToolDef.builder(name).description("d").executor(args -> "ok");
    }

    // ── 模型 ───────────────────────────────────────────────────

    @Test
    void buildIsFinalAndOriginalValidationsHold() throws Exception {
        var b = base("legacy_phase").param("x", "值").readOnly();
        var t = b.build();
        assertEquals(ToolDef.SideEffect.READ, t.sideEffect());
        assertEquals(ToolDef.ResourceClass.LIGHT, t.resourceClass());
        assertEquals(0, t.maxConcurrent());
        assertEquals(0, t.maxOutputChars());
        assertThrows(IllegalStateException.class, () -> b.param("y", "晚加"),
            "build 后不得再加参数");

        assertThrows(IllegalArgumentException.class,
            () -> ToolDef.builder("Bad-Name").executor(a -> "x").build());
        assertThrows(IllegalArgumentException.class,
            () -> base("bad_type").param("p", "text", false, "d").build());
        assertThrows(IllegalStateException.class, () -> ToolDef.builder("no_exec").build());
        assertThrows(IllegalArgumentException.class,
            () -> ToolDef.fromRawSchema("raw_bad", "d", "not-json", true, a -> "x"));
        // 负 timeout 仍钳成 0（旧语义）
        assertEquals(0, base("t0").timeoutMs(-5).build().timeoutMs());
        assertEquals("ok", t.execute(JsonUtils.parseObject("{\"x\":\"1\"}")));
    }

    @Test
    void explicitTradeAndDegradedGovernance() {
        var explicit = base("trade_explicit").sideEffect(ToolDef.SideEffect.TRADE)
            .alwaysAsk().build();
        assertEquals(ToolDef.SideEffect.TRADE, explicit.sideEffect());
        assertTrue(explicit.alwaysAsk());

        var trade = base("trade_tool").trade().build();
        assertEquals(ToolDef.SideEffect.TRADE, trade.sideEffect());
        assertTrue(trade.alwaysAsk());

        assertThrows(IllegalArgumentException.class, () -> base("t_ro").trade().readOnly().build(),
            "只读 + TRADE 必须拒绝");
        assertThrows(IllegalArgumentException.class,
            () -> base("t_noask").sideEffect(ToolDef.SideEffect.TRADE).build());

        var degraded = trade.degraded("stub", "{\"type\":\"object\"}");
        assertEquals(ToolDef.SideEffect.TRADE, degraded.sideEffect());
        assertTrue(degraded.alwaysAsk(), "degraded 不得丢 TRADE 硬闸");
        assertEquals("stub", degraded.description());
    }

    @Test
    void zeroAndNegativeLimitsAndRawSchemaDefaults() {
        var zero = base("zero_limits").maxConcurrent(0).maxOutputChars(0).build();
        assertEquals(0, zero.maxConcurrent());
        assertEquals(0, zero.maxOutputChars());
        assertThrows(IllegalArgumentException.class,
            () -> base("neg_c").maxConcurrent(-1).build());
        assertThrows(IllegalArgumentException.class,
            () -> base("neg_o").maxOutputChars(-1).build());

        var ro = ToolDef.fromRawSchema("raw_read", "d", "{\"type\":\"object\"}", true,
            a -> "ok");
        assertEquals(ToolDef.ResourceClass.LIGHT, ro.resourceClass());
        assertEquals(ToolDef.SideEffect.READ, ro.sideEffect());
        assertEquals(0, ro.maxConcurrent());

        var rw = ToolDef.fromRawSchema("raw_write", "d", null, false, a -> "ok");
        assertEquals(ToolDef.ResourceClass.HEAVY, rw.resourceClass(),
            "非只读 rawSchema 默认按重资源处理（现状契约）");
        assertEquals(ToolDef.SideEffect.WRITE, rw.sideEffect());
        assertEquals("{\"type\":\"object\"}", rw.inputSchema());

        assertThrows(IllegalArgumentException.class,
            () -> ToolDef.fromRawSchema("Bad Raw", "d", "{}", true, a -> "ok"));
    }

    // ── 容器：/api/tools + chat 81 ────────────────────────────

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
                new OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())
            .config(com.jujin.harness.app.AppConfigLoader.load(
                com.jujin.harness.app.AgentApp.class.getClassLoader()))
            .autoDiscovery(false)
            .start();
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void apiToolsKeepsOldFieldsAndAddsGovernance(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();
            var resp = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/tools")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode(), resp.body());
            var root = JsonUtils.parseObject(resp.body());
            var abilities = root.getArray("abilities");
            assertNotNull(abilities);
            assertTrue(abilities.size() > 0);

            Map<String, ToolDef> defs = new LinkedHashMap<>();
            int tools = 0;
            for (int i = 0; i < abilities.size(); i++) {
                var group = abilities.getObject(i);
                var list = group.getArray("tools");
                for (int j = 0; j < list.size(); j++) {
                    var tm = list.getObject(j);
                    tools++;
                    // 旧字段（键名/类型）
                    assertNotNull(tm.getString("name"));
                    assertNotNull(tm.getString("description"));
                    assertTrue(tm.get("readOnly") instanceof Boolean);
                    assertTrue(tm.get("alwaysAsk") instanceof Boolean);
                    // 新字段
                    String se = tm.getString("sideEffect");
                    assertNotNull(se, "缺少 sideEffect: " + tm);
                    assertTrue(List.of("read", "write", "trade").contains(se), se);
                    assertNotNull(tm.getString("resourceClass"));
                    assertTrue(tm.get("maxConcurrent") instanceof Number);
                    assertTrue(tm.get("maxOutputChars") instanceof Number);
                }
            }
            assertTrue(tools > 0);

            // 与 registry 对照抽样
            var registry = app.get(AbilityRegistry.class);
            for (var ability : registry.all()) {
                for (var t : ability.tools(Ability.Bindings.NONE)) defs.put(t.name(), t);
            }
            var backfill = findTool(abilities, "backfill_data");
            var def = defs.get("backfill_data");
            assertNotNull(def);
            assertEquals(def.readOnly(), backfill.get("readOnly"));
            assertEquals(def.alwaysAsk(), backfill.get("alwaysAsk"));
            assertEquals(def.sideEffect().name().toLowerCase(), backfill.getString("sideEffect"));
            assertEquals(def.resourceClass().name().toLowerCase(),
                backfill.getString("resourceClass"));
            assertEquals(def.maxConcurrent(), backfill.getInt("maxConcurrent"));
            assertEquals(def.maxOutputChars(), backfill.getInt("maxOutputChars"));
            assertEquals("heavy", backfill.getString("resourceClass"));
            assertEquals("write", backfill.getString("sideEffect"));
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    private static JsonObject findTool(com.jujin.freeway.commons.json.JsonArray abilities, String name) {
                for (int i = 0; i < abilities.size(); i++) {
            var list = abilities.getObject(i).getArray("tools");
            for (int j = 0; j < list.size(); j++) {
                if (name.equals(list.getObject(j).getString("name"))) return list.getObject(j);
            }
        }
        return null;
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void chatFace81AllClassifiedWithKnownHeavyNetwork(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            var registry = app.get(AbilityRegistry.class);
            var face = registry.resolve(ChatAgent.SPEC, Ability.Bindings.of(Map.of(
                "market", Market.CN, "account", "default", "userId", "d2a-face")));

            assertEquals(85, face.tools().size(), "D2a 基线工具数（E1 后为 85）");
            var names = face.tools().stream().map(ToolDef::name).toList();
            for (var t : face.tools()) {
                assertNotNull(t.sideEffect(), "缺少分类: " + t.name());
                assertNotNull(t.resourceClass(), "缺少资源类别: " + t.name());
                if (t.readOnly()) assertEquals(ToolDef.SideEffect.READ, t.sideEffect(), t.name());
                else assertNotEquals(ToolDef.SideEffect.READ, t.sideEffect(), t.name());
                if (t.sideEffect() == ToolDef.SideEffect.TRADE) {
                    assertTrue(t.alwaysAsk(), "TRADE 必须 alwaysAsk: " + t.name());
                }
            }

            var heavy = List.of("aigu_diagnose", "backfill_data", "batch_analyze",
                "batch_valuations", "ensure_data", "run_diagnosis",
                "screen_fundamentals", "screen_strategy");
            for (String n : heavy) {
                assertTrue(names.contains(n), "chat 面缺少 heavy 工具: " + n);
                assertEquals(ToolDef.ResourceClass.HEAVY, tool(face.tools(), n).resourceClass(), n);
            }
            var network = List.of("web_search", "web_fetch", "search_news",
                "search_research_reports");
            for (String n : network) {
                if (!names.contains(n)) continue;
                assertEquals(ToolDef.ResourceClass.NETWORK,
                    tool(face.tools(), n).resourceClass(), n);
            }
            // 本地知识库/缓存检索不算 NETWORK（LIGHT）
            for (String n : List.of("search_documents", "search_announcements")) {
                if (!names.contains(n)) continue;
                assertEquals(ToolDef.ResourceClass.LIGHT,
                    tool(face.tools(), n).resourceClass(), n + " 是本地检索");
            }
            // 旧权限语义未变：只读/写/硬闸样本
            assertTrue(tool(face.tools(), "get_quote").readOnly());
            assertEquals(ToolDef.SideEffect.READ, tool(face.tools(), "get_quote").sideEffect());
            assertFalse(tool(face.tools(), "backfill_data").readOnly());
            assertEquals(ToolDef.SideEffect.WRITE,
                tool(face.tools(), "backfill_data").sideEffect());
            assertTrue(tool(face.tools(), "backfill_data").alwaysAsk());
            assertFalse(tool(face.tools(), "goal_update").readOnly());
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    private static ToolDef tool(List<ToolDef> tools, String name) {
        return tools.stream().filter(t -> t.name().equals(name)).findFirst()
            .orElseThrow(() -> new AssertionError("缺少工具 " + name));
    }
}
