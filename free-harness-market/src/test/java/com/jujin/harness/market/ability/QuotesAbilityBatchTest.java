package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockQuote;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** batch_quotes 并入 quotes 后的行为（原 OpsAbilityTest 的三条用例迁此）。 */
class QuotesAbilityBatchTest {

    private static ToolDef tool(QuotesAbility a) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("batch_quotes")).findFirst().orElseThrow();
    }

    @Test
    void validatesCount() throws Exception {
        var a = QuotesAbility.withBatchSource(codes -> Map.of());
        assertTrue(tool(a).execute(JsonUtils.parseObject("{\"codes\":[\"600519\"]}"))
            .contains("2–20"));
        var many = new ArrayList<String>();
        for (int i = 0; i < 21; i++) many.add(String.format("%06d", 600000 + i));
        assertTrue(tool(a).execute(JsonUtils.parseObject(JsonUtils.toJson(Map.of("codes", many))))
            .contains("2–20"));
    }

    @Test
    void batchValuationsRequiresService() throws Exception {
        var a = new QuotesAbility(null, null, null, null, null);
        assertTrue(a.autoAllowHeavy("batch_valuations", true), "只读批量估值不再逐次审批");
        var tool = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("batch_valuations")).findFirst().orElseThrow();
        String out = String.valueOf(tool.execute(
            JsonUtils.parseObject("{\"codes\":[\"600519\",\"000001\"]}")));
        assertTrue(out.contains("估值服务不可用"), out);
    }

    @Test
    void codesAcceptObjectsCommaAndSingularAlias() {
        assertEquals(List.of("600519", "000001"),
            QuotesAbility.parseCodes(JsonUtils.parseObject(
                "{\"codes\":[{\"code\":\"600519\"},{\"symbol\":\"000001\"}]}")));
        assertEquals(List.of("600519", "000001"),
            QuotesAbility.parseCodes(JsonUtils.parseObject(
                "{\"codes\":\"600519，000001\"}")));
        assertEquals(List.of("600519"),
            QuotesAbility.parseCodes(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(List.of("600519", "000858"),
            QuotesAbility.parseCodes(JsonUtils.parseObject(
                "{\"codes\":\"[\\\"600519\\\",\\\"000858\\\"]\"}")));
    }

    @Test
    void rowsCarryThreePiece() throws Exception {
        var q = StockQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new BigDecimal("1460"))
            .lastClose(new BigDecimal("1440"))
            .volume(1000).amount(new BigDecimal("1000"))
            .timestamp(Instant.now()).source("tencent").build();
        var a = QuotesAbility.withBatchSource(codes -> Map.of("600519", q));
        var m = JsonUtils.parseObject(tool(a)
            .execute(JsonUtils.parseObject("{\"codes\":[\"600519\",\"000001\"]}")));
        assertEquals(2, m.getInt("count").intValue());
        var first = m.getArray("stocks").getObject(0);
        assertEquals("600519", first.getString("code"));
        assertEquals("tencent", first.getString("source"));
        assertEquals(com.jujin.harness.market.TimeUtils.nowCn().toString(), first.getString("asOf"));
        assertEquals(false, first.getBoolean("degraded"));
        var second = m.getArray("stocks").getObject(1);
        assertEquals(true, second.getBoolean("degraded"), "无报价的代码如实标降级");
        assertTrue(second.getString("degradedReason").contains("无报价"));
    }

    @Test
    void sinaFallbackIsDegradedNotPreferred() throws Exception {
        com.jujin.harness.market.health.SourceHealth.resetForTests();
        var q = StockQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new BigDecimal("1460"))
            .lastClose(new BigDecimal("1440"))
            .volume(1000).amount(new BigDecimal("1000"))
            .timestamp(Instant.now()).source("sina").build();
        var a = QuotesAbility.withBatchSource(codes -> Map.of("600519", q));
        var m = JsonUtils.parseObject(tool(a)
            .execute(JsonUtils.parseObject("{\"codes\":[\"600519\",\"000333\"]}")));
        var first = m.getArray("stocks").getObject(0);
        assertEquals("sina", first.getString("source"));
        assertEquals(true, first.getBoolean("degraded"), "新浪不是首选源");
        assertTrue(first.getString("degradedReason").contains("首选是 tencent"),
            first.getString("degradedReason"));
        var second = m.getArray("stocks").getObject(1);
        assertEquals(true, second.getBoolean("degraded"), "缺失的代码仍如实标降级");
        com.jujin.harness.market.health.SourceHealth.resetForTests();
    }
}
