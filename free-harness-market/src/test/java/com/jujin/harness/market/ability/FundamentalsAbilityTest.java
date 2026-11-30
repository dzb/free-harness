package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.FinDataEntity;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 基本面/事件工具（本地数据只读面）的行为。 */
class FundamentalsAbilityTest {

    private static ToolDef tool(FundamentalsAbility a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    private static FinDataEntity row(String date, String revenue, String net) {
        return new FinDataEntity("600519", LocalDate.parse(date), LocalDate.parse(date),
            new BigDecimal(revenue), new BigDecimal(net), new BigDecimal("18.5"),
            new BigDecimal("12.3"), BigDecimal.ONE, new BigDecimal("91.0"),
            new BigDecimal("52.0"), new BigDecimal("22.0"), new BigDecimal("3.1"),
            new BigDecimal("10.0"), new BigDecimal("11.0"), new BigDecimal("9.8"),
            null, null);
    }

    @Test
    void financialsReturnRecentQuarters() throws Exception {
        var a = FundamentalsAbility.withSources(
            code -> List.of(row("2025-03-31", "500", "250"), row("2025-06-30", "520", "260")),
            null, null, null, null);
        var m = JsonUtils.parseObject(tool(a, "get_financials")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\",\"quarters\":1}")));
        assertEquals(1, m.getInt("count").intValue());
        var q = m.getArray("quarters").getObject(0);
        assertEquals("2025-06-30", q.getString("reportDate"));
        assertEquals(520.0, q.getDouble("revenue"), 1e-9);
    }

    @Test
    void compareFinancialsAlertsOnMismatchedPeriods() throws Exception {
        var a = FundamentalsAbility.withSources(
            code -> "600519".equals(code)
                ? List.of(row("2025-06-30", "50000000000", "25000000000"))
                : List.of(new FinDataEntity(code, LocalDate.parse("2025-03-31"),
                    LocalDate.parse("2025-04-28"), new BigDecimal("20000000000"),
                    new BigDecimal("8000000000"), new BigDecimal("12.0"),
                    new BigDecimal("0.8"), BigDecimal.ONE, new BigDecimal("45.0"),
                    new BigDecimal("40.0"), new BigDecimal("18.0"), new BigDecimal("2.5"),
                    new BigDecimal("8.0"), new BigDecimal("9.0"), new BigDecimal("2.2"),
                    null, null)),
            null, null, null, null);
        String out = tool(a, "compare_financials")
            .execute(JsonUtils.parseObject("{\"codes\":\"600519,000858\"}"));
        assertTrue(out.contains("报告期不一致"), () -> "跨期必须告警: " + out);
        assertTrue(out.contains("600519") && out.contains("000858"));
        assertTrue(out.contains("500.00"), () -> "营收应换算成亿元: " + out);
    }

    @Test
    void compareFinancialsRejectsWrongCodeCount() throws Exception {
        var a = FundamentalsAbility.withSources(code -> List.of(row("2025-06-30", "1", "1")),
            null, null, null, null);
        String out = tool(a, "compare_financials")
            .execute(JsonUtils.parseObject("{\"codes\":\"600519\"}"));
        assertTrue(out.contains("需要 2–5 只股票"));
    }

    @Test
    void dcfProducesValueAndSensitivity() throws Exception {
        var a = FundamentalsAbility.withSources(null, null, null, null, null);
        String out = tool(a, "dcf_valuation").execute(JsonUtils.parseObject(
            "{\"fcf\":10,\"growth\":10,\"discount\":10,\"terminalGrowth\":3,"
                + "\"years\":5,\"netDebt\":0,\"shares\":1,\"price\":150}"));
        assertTrue(out.contains("197."), () -> "基准假设下每股价值约 197: " + out);
        assertTrue(out.contains("上行空间"), out);
        assertTrue(out.contains("WACC \\ 永续"), out);
        assertTrue(out.contains("敏感性"), out);

        String bad = tool(a, "dcf_valuation").execute(JsonUtils.parseObject(
            "{\"fcf\":10,\"growth\":10,\"discount\":3,\"terminalGrowth\":3,\"shares\":1}"));
        assertTrue(bad.contains("折现率必须高于永续增速"), bad);
    }

    @Test
    void eventStudyComputesAbnormalReturns() throws Exception {
        var d0 = LocalDate.parse("2026-01-05");
        // 个股每日 +2%，基准每日 +1% → 每日异常 +1%
        List<KLineBar> stock = List.of(
            bar(d0, 100), bar(d0.plusDays(1), 102), bar(d0.plusDays(2), 104.04),
            bar(d0.plusDays(3), 106.1208), bar(d0.plusDays(4), 108.243216));
        List<KLineBar> bench = List.of(
            bar(d0, 100), bar(d0.plusDays(1), 101), bar(d0.plusDays(2), 102.01),
            bar(d0.plusDays(3), 103.0301), bar(d0.plusDays(4), 104.060401));
        var a = FundamentalsAbility.withBars(null, null,
            (code, from, to) -> bench, (code, from, to) -> stock);
        String out = tool(a, "event_study").execute(JsonUtils.parseObject(
            "{\"code\":\"600519\",\"events\":[\"2026-01-07\"],\"preDays\":1,\"postDays\":1,"
                + "\"benchmark\":\"SH000300\"}"));
        assertTrue(out.contains("| +1 | 1.00% | 3.00% |"), out);
        assertTrue(out.contains("| -1 | 1.00% | 1.00% |"), out);
        assertTrue(out.contains("平均事件窗口 CAR: 3.00%"), out);
        assertTrue(out.contains("events=1/1"), out);
    }

    private static KLineBar bar(LocalDate date, double close) {
        var c = BigDecimal.valueOf(close);
        return new KLineBar() {
            @Override public LocalDate date() { return date; }
            @Override public BigDecimal open() { return c; }
            @Override public BigDecimal high() { return c; }
            @Override public BigDecimal low() { return c; }
            @Override public BigDecimal close() { return c; }
            @Override public long volume() { return 0; }
        };
    }

    @Test
    void announcementsFilterByKeyword() throws Exception {
        var a = FundamentalsAbility.withSources(null,
            null,
            new FundamentalsAbility.AnnouncementSource() {
                @Override public List<String> recent(String code, LocalDate asOf) {
                    return List.of("公告A: 分红方案", "公告B: 股东减持");
                }
                @Override public Optional<LocalDate> latest(String code) {
                    return Optional.of(LocalDate.parse("2025-06-30"));
                }
            }, null, null);
        String out = tool(a, "search_announcements")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\",\"query\":\"分红\"}"));
        assertTrue(out.contains("公告A"));
        assertFalse(out.contains("公告B"));
    }

    @Test
    void irCategoryFiltersAndKeepsPdfLink() throws Exception {
        var ir = new com.jujin.harness.market.cache.AnnouncementsCache.Record(
            LocalDate.of(2026, 8, 20), "投资者关系活动记录表", "投资者关系活动",
            "https://cninfo.example/ir");
        var report = new com.jujin.harness.market.cache.AnnouncementsCache.Record(
            LocalDate.of(2026, 8, 25), "2026年半年度报告", "定期报告",
            "https://cninfo.example/ar");
        var a = FundamentalsAbility.withSources(null, null,
            new FundamentalsAbility.AnnouncementSource() {
                @Override public List<String> recent(String code, LocalDate asOf) { return List.of(); }
                @Override public Optional<LocalDate> latest(String code) {
                    return Optional.of(LocalDate.of(2026, 8, 25));
                }
                @Override public List<com.jujin.harness.market.cache.AnnouncementsCache.Record>
                        records(String code, LocalDate asOf) {
                    return List.of(report, ir);
                }
            }, null, null);
        String out = tool(a, "search_announcements").execute(JsonUtils.parseObject(
            "{\"code\":\"600519\",\"category\":\"ir\"}"));
        assertTrue(out.contains("投资者关系活动记录表"), out);
        assertFalse(out.contains("半年度报告"), out);
        assertTrue(out.contains("https://cninfo.example/ir"), "纪要要带 PDF 原文链接");
    }

    @Test
    void corporateEventsMapFields() throws Exception {
        var ev = new CorporateEventStore.CorporateEvent(LocalDate.parse("2025-06-26"),
            new BigDecimal("28.02"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "hithink-dump");
        var a = FundamentalsAbility.withSources(null, null, null, code -> List.of(ev), null);
        var m = JsonUtils.parseObject(tool(a, "get_corporate_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(1, m.getInt("count").intValue());
        var e = m.getArray("events").getObject(0);
        assertEquals("2025-06-26", e.getString("exDate"));
        assertEquals("hithink-dump", e.getString("source"));
    }

    @Test
    void corporateEventsAreCappedAndNewestFirst() throws Exception {
        var list = new java.util.ArrayList<CorporateEventStore.CorporateEvent>();
        for (int i = 0; i < 60; i++) {
            list.add(new CorporateEventStore.CorporateEvent(
                LocalDate.of(2015, 1, 1).plusDays(i),
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "manual"));
        }
        var a = FundamentalsAbility.withSources(null, null, null, code -> list, null);
        var m = JsonUtils.parseObject(tool(a, "get_corporate_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(50, m.getInt("count").intValue(), "默认上限 50");
        var first = m.getArray("events").getObject(0);
        assertEquals("2015-03-01", first.getString("exDate"), "按除权日倒序取最新");
        var small = JsonUtils.parseObject(tool(a, "get_corporate_events")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\",\"limit\":5}")));
        assertEquals(5, small.getInt("count").intValue());
    }

    @Test
    void missingDataSaysSoWithoutFabrication() throws Exception {
        var a = FundamentalsAbility.withSources(code -> List.of(), null, null, null, null);
        assertTrue(tool(a, "get_financials").execute(JsonUtils.parseObject("{\"code\":\"600519\"}"))
            .contains("本地无该码财报数据"));
        assertTrue(tool(a, "get_consensus").execute(JsonUtils.parseObject("{\"code\":\"600519\"}"))
            .contains("未接入"));
    }
}
