package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.client.FundFlowClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 显式 degraded/error：四个数据工具接入 ToolReply 后的状态判定。 */
class ToolReplyStatusTest {

    private static ToolDef tool(com.jujin.harness.agent.ability.Ability a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void quoteWithoutServiceIsError() throws Exception {
        var a = new QuotesAbility(null, null, null, null, null);
        var r = tool(a, "get_quote").executeReply(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertFalse(r.ok());
        assertFalse(r.legacy(), "显式 error 不是 legacy");
    }

    @Test
    void fundFlowWithoutDataIsDegradedNotFailed() throws Exception {
        var a = MarketDataAbility.withFundFlowSource(new MarketDataAbility.FundFlowSource() {
            @Override public FundFlowClient.FundFlowData fetch(String code) { return null; }
            @Override public java.math.BigDecimal fetchNorthboundNet() { return null; }
        });
        var r = tool(a, "get_fund_flow").executeReply(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertTrue(r.ok(), "取不到数据是成功但降级");
        assertTrue(r.degraded());
        assertEquals("无资金流数据", r.meta().get("degradedReason"));
    }

    @Test
    void signalsSuccessAndFailureHaveExplicitStatus() throws Exception {
        var ok = MarketDataAbility.withSignalSource((c, d) -> "无上榜记录");
        var okReply = tool(ok, "get_signals").executeReply(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertTrue(okReply.ok());
        assertFalse(okReply.degraded());

        var bad = MarketDataAbility.withSignalSource((c, d) -> { throw new IOException("upstream"); });
        var badReply = tool(bad, "get_signals").executeReply(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertFalse(badReply.ok());
        assertTrue(badReply.text().contains("龙虎榜取数失败"));
    }
}
