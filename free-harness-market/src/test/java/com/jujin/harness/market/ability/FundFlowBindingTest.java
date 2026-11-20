package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.client.FundFlowClient;
import com.jujin.harness.market.health.SourceHealth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code get_fund_flow} 的 code 绑定语义：
 * 始终注册 / 显式参数优先 / 绑定代码兜底 / 两者皆空时明确要代码。
 */
class FundFlowBindingTest {

    /** 假取数口：记录被请求的代码，返回带当日日期的固定数据。 */
    private static final class Fake implements MarketDataAbility.FundFlowSource {
        final List<String> asked = new ArrayList<>();
        /** 返回数据日（默认当天；传旧日期可验证降级口径）。 */
        final String date;

        Fake() { this(com.jujin.harness.market.TimeUtils.nowCn().toString()); }

        Fake(String date) { this.date = date; }

        @Override public FundFlowClient.FundFlowData fetch(String code) {
            asked.add(code);
            return new FundFlowClient.FundFlowData(code, "贵州茅台", new BigDecimal("1460"),
                new BigDecimal("1.2"), "主力流入", null, null, null, null, date, "eastmoney");
        }

        @Override public BigDecimal fetchNorthboundNet() { return new BigDecimal("3.5"); }
    }

    @BeforeEach
    void resetHealth() {
        SourceHealth.resetForTests();
    }

    private static ToolDef tool(Ability.Bindings bindings, Fake fake) {
        return MarketDataAbility.withFundFlowSource(fake).tools(bindings).stream()
            .filter(t -> "get_fund_flow".equals(t.name())).findFirst().orElse(null);
    }

    @Test
    void registeredEvenWithoutBinding() {
        assertNotNull(tool(Ability.Bindings.NONE, new Fake()),
            "无 code 绑定也必须注册 get_fund_flow（否则普通对话里用不了）");
    }

    @Test
    void explicitCodeWorksWithoutBinding() throws Exception {
        var fake = new Fake();
        String out = tool(Ability.Bindings.NONE, fake)
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));

        assertEquals(List.of("600519"), fake.asked);
        assertTrue(out.contains("source=eastmoney"), out);
        assertTrue(out.contains("asOf=" + com.jujin.harness.market.TimeUtils.nowCn()), out);
        // 未降级时按全局口径只打 source/asOf（get_quote/search_news 一致），不写 degraded=false
        assertFalse(out.contains("degraded=true"), out);
        assertFalse(out.contains("不可用"),
            "成功结果不得含「不可用」（AgentRunner.classifyOutcome 会误判为工具失败）: " + out);
    }

    @Test
    void staleDataCarriesDegradedFlag() throws Exception {
        var fake = new Fake(com.jujin.harness.market.TimeUtils.nowCn().minusDays(5).toString());
        String out = tool(Ability.Bindings.NONE, fake)
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));

        assertTrue(out.contains("degraded=true"), "资金流落后 >2 天必须标降级: " + out);
        assertTrue(out.contains("资金流落后"), out);
    }

    @Test
    void noBindingAndNoCodeAsksForCode() throws Exception {
        var fake = new Fake();
        String out = tool(Ability.Bindings.NONE, fake)
            .execute(JsonUtils.parseObject("{}"));

        assertEquals("请给出 6 位股票代码（例如 600519）", out);
        assertTrue(fake.asked.isEmpty(), "没有代码就不该打源");
    }

    @Test
    void boundCodeUsedWhenArgMissing() throws Exception {
        var fake = new Fake();
        String out = tool(Ability.Bindings.of("code", "000001"), fake)
            .execute(JsonUtils.parseObject("{}"));

        assertEquals(List.of("000001"), fake.asked, "缺省必须用绑定代码");
        assertTrue(out.contains("source=eastmoney"), out);
    }

    @Test
    void explicitCodeOverridesBinding() throws Exception {
        var fake = new Fake();
        tool(Ability.Bindings.of("code", "000001"), fake)
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));

        assertEquals(List.of("600519"), fake.asked, "显式参数优先于绑定");
    }

    @Test
    void invalidExplicitCodeRejected() throws Exception {
        var fake = new Fake();
        String out = tool(Ability.Bindings.of("code", "000001"), fake)
            .execute(JsonUtils.parseObject("{\"code\":\"abc\"}"));

        assertTrue(out.contains("非法股票代码"), out);
        assertTrue(fake.asked.isEmpty(), "非法代码不该打源，也不该悄悄用绑定代码");
    }
}
