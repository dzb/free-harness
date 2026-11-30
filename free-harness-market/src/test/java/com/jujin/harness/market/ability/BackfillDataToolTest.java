package com.jujin.harness.market.ability;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工具面：参数校验与地板拒绝（走 ToolDef 的 executor，不需要真实回填服务）。
 */
class BackfillDataToolTest {

    /** 无依赖构造：backfill/coverage 都是 null，只测参数分支（不会真的启动采集）。 */
    private static DataRouterAbility ability() {
        return new DataRouterAbility(null, null);
    }

    private static String run(String tool, Map<String, Object> args) throws Exception {
        for (var def : ability().tools(null)) {
            if (def.name().equals(tool)) {
                return String.valueOf(def.execute(
                    com.jujin.freeway.commons.json.JsonUtils.parseObject(
                        com.jujin.freeway.commons.json.JsonUtils.toJson(args))));
            }
        }
        return "工具不存在: " + tool;
    }

    @Test
    void backfillRequiresCodeOrAll() throws Exception {
        String out = run("backfill_data", Map.of("since", "2020-01-01"));
        assertTrue(out.contains("code") && out.contains("all"), "必须提示 code 或 all=true: " + out);
    }

    @Test
    void backfillRejectsSinceBeforeFloor() throws Exception {
        String out = run("backfill_data", Map.of("code", "600519", "since", "2010-01-01"));
        assertTrue(out.contains("2015-01-01"), "必须写明地板日期: " + out);
        assertTrue(out.contains("早于"), "必须是明确拒绝而不是静默钳制: " + out);
    }

    @Test
    void backfillRejectsBadDateFormat() throws Exception {
        String out = run("backfill_data", Map.of("code", "600519", "since", "2020/01/01"));
        assertTrue(out.contains("YYYY-MM-DD"), "日期格式错误要明确提示: " + out);
    }

    @Test
    void backfillReportsUnavailableServiceAfterValidation() throws Exception {
        // 参数合法但服务缺失（无容器场景）→ 如实报不可用，而不是假装已启动
        String out = run("backfill_data", Map.of("code", "600519", "since", "2020-01-01"));
        assertTrue(out.contains("不可用"), out);
    }

    @Test
    void coverageToolReportsUnavailableWithoutService() throws Exception {
        String out = run("data_status", Map.of("code", "600519"));
        assertTrue(out.contains("不可用"), out);
    }

    @Test
    void toolsAdvertiseDataEntries() {
        var names = ability().tools(null).stream().map(d -> d.name()).toList();
        assertTrue(names.contains("data_status"));
        assertTrue(names.contains("ensure_data"));
        assertTrue(names.contains("backfill_data"));
        assertFalse(names.contains("resolve_data"), "路由建议已并入 data_status，不应保留重复入口");
    }

    @Test
    void floorIsCollectSettingsValue() {
        // 地板单一口径：工具拒绝文案里的日期就是 CollectSettings 的地板
        assertEquals(LocalDate.of(2015, 1, 1),
            com.jujin.harness.kernel.CollectSettings.klineEarliest());
        assertEquals(List.of("override", "install", "home-pool", "first-run-install", "first-run-home"),
            List.of(com.jujin.harness.kernel.DataLayout.SOURCE_OVERRIDE,
                com.jujin.harness.kernel.DataLayout.SOURCE_INSTALL,
                com.jujin.harness.kernel.DataLayout.SOURCE_HOME_POOL,
                com.jujin.harness.kernel.DataLayout.SOURCE_FIRST_RUN_INSTALL,
                com.jujin.harness.kernel.DataLayout.SOURCE_FIRST_RUN_HOME));
    }
}
