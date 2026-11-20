package com.jujin.harness.market.ability;

import com.jujin.harness.market.client.FundFlowClient;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/** get_fund_flow 的三件套：数据日 / 滞后阈值（2 天）/ 空结果。 */
class MarketDataMetaTest {

    private static FundFlowClient.FundFlowData ff(String date) {
        return new FundFlowClient.FundFlowData("600519", "贵州茅台", new BigDecimal("1460"),
            new BigDecimal("1.2"), "主力流入", null, null, null, null, date, "eastmoney");
    }

    @Test
    void freshFundFlowIsNotDegraded() {
        String today = com.jujin.harness.market.TimeUtils.nowCn().toString();
        String line = MarketDataAbility.fundFlowMetaLine(ff(today));
        assertTrue(line.contains("source=eastmoney"));
        assertTrue(line.contains("asOf=" + today));
        assertFalse(line.contains("degraded=true"), line);
    }

    @Test
    void oneDayLagToleratedTwoPlusDegraded() {
        String oneDay = com.jujin.harness.market.TimeUtils.nowCn().minusDays(1).toString();
        assertFalse(MarketDataAbility.fundFlowMetaLine(ff(oneDay)).contains("degraded=true"),
            "资金流滞后 1 天属正常");
        String fiveDays = com.jujin.harness.market.TimeUtils.nowCn().minusDays(5).toString();
        String line = MarketDataAbility.fundFlowMetaLine(ff(fiveDays));
        assertTrue(line.contains("degraded=true"), line);
        assertTrue(line.contains("资金流落后"), line);
    }

    @Test
    void sinaFallbackIsReportedHonestly() {
        // 东财被 CDN 封锁时客户端回落新浪：来源必须如实写 sina，并标「换源」降级
        var today = com.jujin.harness.market.TimeUtils.nowCn().toString();
        var ff = new FundFlowClient.FundFlowData("600519", null, null, new BigDecimal("4.6"),
            "主力流入", null, null, null, null, today, "sina");
        String line = MarketDataAbility.fundFlowMetaLine(ff);
        assertTrue(line.contains("source=sina"), line);
        assertTrue(line.contains("degraded=true"), line);
        assertTrue(line.contains("服务源不是首选"), line);
    }

    @Test
    void emptyFundFlowIsDegraded() {
        String line = MarketDataAbility.fundFlowMetaLine(null);
        assertTrue(line.contains("degraded=true"));
        assertTrue(line.contains("无资金流数据"));
    }
}
