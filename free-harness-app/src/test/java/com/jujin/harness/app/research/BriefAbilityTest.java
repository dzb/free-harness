package com.jujin.harness.app.research;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.AccountStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 研究简报 — 自选语境/诊断/thesis/笔记的汇总与降级。 */
class BriefAbilityTest {

    private static ToolDef tool(BriefAbility a) {
        return a.tools(Ability.Bindings.NONE).get(0);
    }

    @Test
    void briefAggregatesAllResearchState() throws Exception {
        var today = TimeUtils.nowCn();
        var a = BriefAbility.withSources(
            account -> List.of(new AccountStore.WatchItem("600519", "提价预期",
                "跌破 1500 复核", "2026-11-01")),
            codes -> Map.of(),
            (code, limit) -> List.of(Map.of(
                "date", today.toString(), "decision", "BUY", "confidence", 70,
                "keyFactor", "提价落地")),
            limit -> List.of(Map.of(
                "code", "600519", "title", "高端白酒修复", "status", "active",
                "targetPrice", "1800", "horizon", "6个月",
                "catalysts", List.of(Map.of(
                    "date", today.plusDays(10).toString(), "label", "提价公告")))),
            limit -> List.of(Map.of(
                "ts", today.toString(), "code", "600519", "title", "渠道",
                "text", "经销商库存下降")));

        String out = tool(a).execute(com.jujin.freeway.commons.json.JsonUtils.parseObject("{}"));

        assertTrue(out.contains("研究简报"), out);
        assertTrue(out.contains("关注: 提价预期"), out);
        assertTrue(out.contains("触发: 跌破 1500 复核"), out);
        assertTrue(out.contains("BUY") && out.contains("信心 70"), out);
        assertTrue(out.contains("高端白酒修复") && out.contains("目标 1800"), out);
        assertTrue(out.contains("提价公告"), out);
        assertTrue(out.contains("经销商库存下降"), out);
        // 行情源不可用不应导致整份简报失败
        assertTrue(out.contains("无行情") || out.contains("行情暂不可用"), out);
    }

    @Test
    void emptyWatchlistWithoutCodesIsActionable() throws Exception {
        var a = BriefAbility.withSources(
            account -> List.of(), codes -> Map.of(), (c, l) -> List.of(),
            l -> List.of(), l -> List.of());
        String out = tool(a).execute(com.jujin.freeway.commons.json.JsonUtils.parseObject("{}"));
        assertTrue(out.contains("自选为空"), out);
    }

    @Test
    void exportWritesReportAndReturnsUrl(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
        throws Exception {
        var a = BriefAbility.withReports(
            account -> List.of(), codes -> Map.of(), (c, l) -> List.of(),
            l -> List.of(), l -> List.of(), new ReportStore(dir.resolve("reports")));
        var export = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("export_research_report")).findFirst().orElseThrow();
        String out = export.execute(com.jujin.freeway.commons.json.JsonUtils.parseObject(
            "{\"title\":\"白酒复盘\",\"markdown\":\"结论：继续持有\",\"code\":\"600519\"}"));
        assertTrue(out.contains("/api/reports/"), out);
        assertTrue(out.contains("白酒复盘"), out);
        assertTrue(a.autoAllow("export_research_report", false),
            "本地文件导出属低风险写，免二次确认");
        assertFalse(a.autoAllow("unknown_write", false));
    }

    @Test
    void explicitCodesOverrideWatchlist() throws Exception {
        var a = BriefAbility.withSources(
            account -> List.of(new AccountStore.WatchItem("600519", "", "", "")),
            codes -> Map.of(), (c, l) -> List.of(), l -> List.of(), l -> List.of());
        String out = tool(a).execute(
            com.jujin.freeway.commons.json.JsonUtils.parseObject("{\"codes\":\"000858\"}"));
        assertTrue(out.contains("000858"), out);
        assertFalse(out.contains("600519"), "指定 codes 时应只看指定范围");
    }
}
