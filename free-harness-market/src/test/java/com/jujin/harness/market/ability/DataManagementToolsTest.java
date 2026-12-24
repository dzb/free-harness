package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 数据维护三件套：参数校验 / 返回形状 / 防重入 / 精简截断。 */
class DataManagementToolsTest {

    private static ToolDef tool(DataRouterAbility a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> name.equals(t.name())).findFirst().orElseThrow();
    }

    private static DataRouterAbility withPeriods(boolean startResult, Map<String, Object> status) {
        return DataRouterAbility.withOps(new DataRouterAbility.PeriodsOps() {
            @Override public boolean start(Market market) { return startResult; }
            @Override public Map<String, Object> status() { return status; }
        }, null);
    }

    private static DataRouterAbility withEvents(boolean enabled, int syncCount,
                                                Map<String, Object> audit) {
        return DataRouterAbility.withOps(null, new DataRouterAbility.EventsOps() {
            @Override public boolean enabled() { return enabled; }
            @Override public int sync(String code) { return syncCount; }
            @Override public Map<String, Object> audit(String code) { return audit; }
        });
    }

    // ── rebuild_periods ─────────────────────────────────────

    @Test
    void rebuildStartsAndReportsShape() throws Exception {
        var a = withPeriods(true, Map.of());
        var m = JsonUtils.parseObject(tool(a, "rebuild_periods")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("started", m.getString("state"));
        assertEquals("CN", m.getString("market"));
        assertTrue(m.getString("hint").contains("get_job_status"));
        assertTrue(m.getString("hint").contains("不消耗数据源配额"));
    }

    @Test
    void rebuildReentryReportsRunning() throws Exception {
        var a = withPeriods(false, Map.of("running", true, "total", 5533, "done", 10, "failed", 0));
        var m = JsonUtils.parseObject(tool(a, "rebuild_periods")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("running", m.getString("state"));
        assertTrue(m.getString("hint").contains("不要重复触发"));
    }

    @Test
    void rebuildRejectsNonCnMarket() throws Exception {
        var a = withPeriods(true, Map.of());
        String out = tool(a, "rebuild_periods").execute(JsonUtils.parseObject("{\"market\":\"US\"}"));
        assertTrue(out.contains("只支持 CN"), out);
    }

    @Test
    void rebuildProgressShape() throws Exception {
        var status = new LinkedHashMap<String, Object>();
        status.put("running", true);
        status.put("total", 5533);
        status.put("done", 1200);
        status.put("failed", 3);
        var a = withPeriods(true, status);
        var m = JsonUtils.parseObject(tool(a, "get_job_status")
            .execute(JsonUtils.parseObject("{\"kind\":\"rebuild\"}")));
        assertEquals(true, m.getBoolean("running"));
        assertEquals(5533, m.getInt("total").intValue());
        assertEquals(1200, m.getInt("done").intValue());
        assertEquals(3, m.getInt("failed").intValue());
    }

    @Test
    void missingServiceIsExplicit() throws Exception {
        var a = DataRouterAbility.withOps(null, null);
        assertEquals("周/月线重建服务不可用",
            tool(a, "rebuild_periods").execute(JsonUtils.parseObject("{}")));
        assertEquals("事件同步服务不可用",
            tool(a, "sync_events").execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
    }

    // ── sync_events ─────────────────────────────────────────

    @Test
    void syncRequiresValidCode() throws Exception {
        var a = withEvents(true, 5, Map.of());
        String out = tool(a, "sync_events").execute(JsonUtils.parseObject("{}"));
        assertTrue(out.contains("code 参数缺失或非法"), out);
        assertTrue(tool(a, "sync_events").execute(JsonUtils.parseObject("{\"code\":\"abc\"}"))
            .contains("code 参数缺失或非法"));
    }

    @Test
    void syncDisabledSourceIsExplicitNotZero() throws Exception {
        var a = withEvents(false, 0, Map.of());
        String out = tool(a, "sync_events").execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertTrue(out.contains("事件源未配置"), out);
        assertFalse(out.contains("\"synced\":0"), "不能把未配置伪装成 synced=0: " + out);
    }

    @Test
    void syncReturnsCountAndHint() throws Exception {
        var a = withEvents(true, 641, Map.of());
        var m = JsonUtils.parseObject(tool(a, "sync_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals("done", m.getString("state"));
        assertEquals(641, m.getInt("synced").intValue());
        assertTrue(m.getString("hint").contains("rebuild_periods"));
    }

    @Test
    void syncZeroIsExplained() throws Exception {
        var a = withEvents(true, 0, Map.of());
        var m = JsonUtils.parseObject(tool(a, "sync_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(0, m.getInt("synced").intValue());
        assertTrue(m.getString("hint").contains("无新事件"), m.getString("hint"));
    }

    // ── audit_events ────────────────────────────────────────

    @Test
    void auditTruncatesLongLists() throws Exception {
        var report = new LinkedHashMap<String, Object>();
        report.put("code", "600519");
        report.put("verdict", "divergent");
        var big = new ArrayList<Object>();
        for (int i = 0; i < 30; i++) big.add("d" + i);
        report.put("diffs", big);

        var a = withEvents(true, 0, report);
        var m = JsonUtils.parseObject(tool(a, "audit_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(20, m.getArray("diffs").size());
        assertEquals(30, m.getInt("diffsTotal").intValue());
        assertEquals(true, m.getBoolean("truncated"));
        assertEquals("divergent", m.getString("verdict"));
    }

    @Test
    void auditKeepsSmallReportsIntact() throws Exception {
        var report = new LinkedHashMap<String, Object>();
        report.put("code", "600519");
        report.put("sourceEvents", 8);
        report.put("comparedDates", 640);
        report.put("verdict", "consistent");
        var a = withEvents(true, 0, report);
        var m = JsonUtils.parseObject(tool(a, "audit_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(8, m.getInt("sourceEvents").intValue());
        assertEquals(640, m.getInt("comparedDates").intValue());
        assertEquals("consistent", m.getString("verdict"));
        assertFalse(m.containsKey("truncated"));
    }

    // ── 审批策略 ────────────────────────────────────────────

    @Test
    void writeToolsAreAutoAllowedReadOnlyStays() {
        var a = withPeriods(true, Map.of());
        assertTrue(a.autoAllow("rebuild_periods", false), "本地幂等重建免审批");
        assertTrue(a.autoAllow("sync_events", false), "幂等事件同步免审批");
        assertTrue(a.autoAllow("audit_events", true));
        assertFalse(a.autoAllow("some_other_write", false), "别顺手放行其它写工具");
        assertFalse(a.autoAllow("backfill_data", false), "深度回填必须走 HITL 审批");
        assertTrue(a.autoAllowHeavy("ensure_data", false), "幂等按需采集不再逐次审批");
        assertFalse(a.autoAllowHeavy("backfill_data", false), "深度回填仍须逐次审批");
        assertTrue(a.autoAllow("get_job_status", true), "任务进度只读");
    }

    @Test
    void compactPureFunction() {
        var report = new LinkedHashMap<String, Object>();
        report.put("list", List.of(1, 2, 3, 4, 5));
        report.put("scalar", "x");
        var out = DataRouterAbility.compact(report, 2);
        assertEquals(List.of(1, 2), out.get("list"));
        assertEquals(5, out.get("listTotal"));
        assertEquals(true, out.get("truncated"));
        assertEquals("x", out.get("scalar"));
    }
}
