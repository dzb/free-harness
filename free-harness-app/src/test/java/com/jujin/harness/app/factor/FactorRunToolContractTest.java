package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E2 工具合同：factor_run/run_status/run_cancel/screen_factor 的治理元数据与参数。 */
class FactorRunToolContractTest {

    private final FactorRunAbility ability = new FactorRunAbility();

    private ToolDef tool(String name) {
        return tool(ability, name);
    }

    private static ToolDef tool(FactorRunAbility a, String name) {
        return a.tools(Ability.Bindings.of(Map.of("userId", "local"))).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> params(ToolDef t) {
        Object props = t.inputSchemaMap().get("properties");
        assertTrue(props instanceof Map<?, ?>);
        return ((Map<?, ?>) props).keySet().stream().map(String::valueOf).toList();
    }

    @Test
    void exposesFourTools() {
        assertEquals("factor-run", ability.id());
        assertEquals(List.of("factor_run", "factor_run_status", "factor_run_cancel",
                "screen_factor"),
            ability.tools(Ability.Bindings.NONE).stream().map(ToolDef::name).toList());
    }

    @Test
    void factorRunIsWriteHeavyAndAlwaysAsk() {
        var t = tool("factor_run");
        assertFalse(t.readOnly());
        assertTrue(t.alwaysAsk(), "factor_run 必须逐次审批");
        assertEquals(ToolDef.ResourceClass.HEAVY, t.resourceClass());
        assertEquals(120_000L, t.timeoutMs());
        assertTrue(params(t).containsAll(List.of("factorRef", "start", "end")));
        Object required = t.inputSchemaMap().get("required");
        assertTrue(required instanceof List<?> req && req.contains("factorRef")
            && req.contains("start") && req.contains("end"), String.valueOf(required));
    }

    @Test
    void statusIsReadLightAndCancelIsAsk() {
        var status = tool("factor_run_status");
        assertTrue(status.readOnly());
        assertFalse(status.alwaysAsk());
        assertEquals(ToolDef.ResourceClass.LIGHT, status.resourceClass());
        assertEquals(5_000L, status.timeoutMs());
        assertEquals(List.of("runId"), params(status));

        var cancel = tool("factor_run_cancel");
        assertTrue(cancel.alwaysAsk());
        assertEquals(5_000L, cancel.timeoutMs());
        assertEquals(List.of("runId"), params(cancel));
    }

    @Test
    void screenFactorIsReadHeavy() {
        var t = tool("screen_factor");
        assertTrue(t.readOnly());
        assertFalse(t.alwaysAsk());
        assertEquals(ToolDef.ResourceClass.HEAVY, t.resourceClass());
        assertEquals(120_000L, t.timeoutMs());
        assertTrue(params(t).containsAll(List.of("profileId", "date", "params")));
    }

    // ── 真实 service 接线 ────────────────────────────────────

    private static final String D1 = "2026-12-01";
    private static final String D2 = "2026-12-02";

    private static final class Fake implements com.jujin.harness.factor.dsl.FactorDataProvider {
        final List<String> codes = java.util.stream.IntStream.range(0, 25)
            .mapToObj(i -> "c" + i).toList();

        @Override public List<String> tradingDates(String start, String end) {
            return List.of(D1, D2);
        }
        @Override public List<String> universeCodes(int limit) {
            return codes.subList(0, Math.min(limit, codes.size()));
        }
        @Override public Double value(String code, String date, String field) {
            return "close".equals(field) ? (double) codes.indexOf(code) : null;
        }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    private FactorRunAbility serviceAbility(java.nio.file.Path dir) {
        var registry = new com.jujin.harness.factor.dsl.FactorDslRegistry(dir.resolve("reg"));
        assertTrue(registry.createDraft("rf", "rf", "",
            "factor rf { value: close; }", List.of(), "u").ok());
        assertTrue(registry.markValidated("rf", 1, "v").ok());
        var service = new com.jujin.harness.factor.run.DefaultFactorRunService(
            registry, new Fake(), dir.resolve("values"));
        return new FactorRunAbility(service,
            (pid, date, min, limit, params) -> Map.of("profileId", pid, "date", date,
                "matched", 0, "rows", List.of()));
    }

    @Test
    void runStatusCancelUseRealService(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var a = serviceAbility(dir);
        String runId = JsonUtils.parseObject(tool(a, "factor_run").execute(
            JsonUtils.parseObject("{\"factorRef\":\"custom:rf@1\","
                + "\"start\":\"" + D1 + "\",\"end\":\"" + D2 + "\"}")))
            .getString("runId");
        assertTrue(runId.startsWith("fr-"), runId);

        String state = "";
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end) {
            state = JsonUtils.parseObject(tool(a, "factor_run_status").execute(
                JsonUtils.parseObject("{\"runId\":\"" + runId + "\"}")))
                .getObject("status").getString("state");
            if ("completed".equals(state) || "failed".equals(state)) break;
            Thread.sleep(10);
        }
        assertEquals("completed", state);

        var unknown = tool(a, "factor_run_status").executeReply(
            JsonUtils.parseObject("{\"runId\":\"fr-missing\"}"));
        assertFalse(unknown.ok());
        assertTrue(unknown.text().contains("运行不存在"), unknown.text());

        var cancelUnknown = JsonUtils.parseObject(tool(a, "factor_run_cancel").execute(
            JsonUtils.parseObject("{\"runId\":\"fr-missing\"}")));
        assertTrue(cancelUnknown.getBoolean("ok"));
        assertFalse(cancelUnknown.getBoolean("cancelled"));

        var screen = tool(a, "screen_factor").executeReply(JsonUtils.parseObject(
            "{\"profileId\":\"p\",\"date\":\"" + D1 + "\"}"));
        assertTrue(screen.ok(), screen.text());
        var screenBody = JsonUtils.parseObject(screen.text());
        assertEquals("p", screenBody.getString("profileId"));
        assertEquals(D1, screenBody.getString("date"));
        assertEquals(0, screenBody.getInt("matched"));
        assertTrue(screenBody.getArray("rows").isEmpty());
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void chatFaceHas89ToolsIncludingFactorRun() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("e2-face");
        var previous = new java.util.LinkedHashMap<String, String>();
        for (String key : List.of("harness.app.dir", "harness.data.dir", "harness.config.dir",
            "harness.runtime.dir", "harness.log.dir", "freeway.db.url",
            "freeway.db.username", "freeway.db.password", "freeway.data.firstboot.skip",
            "freeway.data.warmup.skip", "freeway.data.catchup.skip",
            "freeway.data.universe.autoseed", "freeway.scheduler.daily.skip", "LLM_API_KEY")) {
            previous.put(key, System.getProperty(key));
        }
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases dbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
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
            java.nio.file.Files.createDirectories(
                com.jujin.harness.kernel.DataLayout.cacheDir());
            java.nio.file.Files.writeString(
                com.jujin.harness.kernel.DataLayout.cacheDir().resolve("stocks.jsonl"),
                "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
            app = com.jujin.freeway.boot.FreewayApp.create(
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
                .autoDiscovery(false).start();
            dbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            var face = app.get(com.jujin.harness.agent.ability.AbilityRegistry.class)
                .resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                    Ability.Bindings.of(Map.of("market", com.jujin.harness.market.Market.CN,
                        "account", "default", "userId", "e2-face")));
            var names = face.tools().stream().map(ToolDef::name).toList();
            assertEquals(89, names.size(), "chat 工具面变化: " + names);
            assertTrue(names.containsAll(List.of("factor_run", "factor_run_status",
                "factor_run_cancel", "screen_factor")), names.toString());
        } finally {
            if (app != null) app.close();
            if (dbs != null) dbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            for (var e : previous.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
