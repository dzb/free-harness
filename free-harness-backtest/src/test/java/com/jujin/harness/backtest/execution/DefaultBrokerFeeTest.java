package com.jujin.harness.backtest.execution;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** A 股基础费用：佣金最低 5 元、卖出印花税、过户费、3 参零费兼容。 */
class DefaultBrokerFeeTest {

    @Test
    void standardFeesIncludeMinCommissionTransferAndSellStampTax() {
        var b = DefaultBroker.standard();
        // 10000 元：佣金 2.5 < 5 → 5；过户费 0.1；滑点 10
        assertEquals(15.1, b.buyFee(10_000), 1e-6);
        // 卖出：印花税 5 + 佣金 5 + 过户费 0.1 + 滑点 10
        assertEquals(20.1, b.sellFee(10_000), 1e-6);
        // 大额佣金按比例：100000 * 0.00025 = 25 > 5；过户费 1；滑点 100
        assertEquals(126.0, b.buyFee(100_000), 1e-6);
        assertEquals(176.0, b.sellFee(100_000), 1e-6);
        assertEquals(0.0, b.buyFee(0), 0.0);
        assertEquals(0.0, b.sellFee(-1), 0.0);
    }

    @Test
    void lowAmountChargedMinFiveYuan() {
        var b = DefaultBroker.standard();
        assertEquals(5.0 + 500 * 0.00001 + 500 * 0.001, b.buyFee(500), 1e-6);
        assertEquals(500 * 0.0005 + 5.0 + 500 * 0.00001 + 500 * 0.001,
            b.sellFee(500), 1e-6);
    }

    @Test
    void legacyThreeArgZeroFeesStayZeroAndExplicitFieldsWork() {
        assertEquals(0.0, new DefaultBroker(0, 0, 0).buyFee(10_000), 0.0);
        assertEquals(0.0, new DefaultBroker(0, 0, 0).sellFee(10_000), 0.0);
        // 显式 5 参：可精确控制过户费与最低佣金
        var custom = new DefaultBroker(0.0005, 0.00025, 0.0, 0.00001, 5.0);
        assertEquals(5.1, custom.buyFee(10_000), 1e-6);
        assertEquals(10.1, custom.sellFee(10_000), 1e-6);
        var noMin = new DefaultBroker(0.0, 0.00025, 0.0, 0.0, 0.0);
        assertEquals(2.5, noMin.buyFee(10_000), 1e-6);
    }
}
