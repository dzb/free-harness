package com.jujin.harness.backtest.execution;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** C1 成交模型：DefaultBroker 精确费用（最低佣金/印花税/过户费/滑点/零费率兼容）。 */
class DefaultBrokerFeeContractTest {

    @Test
    void standardBrokerBuyAndSellFeesAreExact() {
        var b = DefaultBroker.standard();
        assertEquals(DefaultBroker.DEFAULT_STAMP_TAX, b.stampTax(), 0.0);
        assertEquals(DefaultBroker.DEFAULT_COMMISSION, b.commission(), 0.0);
        assertEquals(DefaultBroker.DEFAULT_SLIPPAGE, b.slippage(), 0.0);
        assertEquals(DefaultBroker.DEFAULT_TRANSFER_FEE, b.transferFee(), 0.0);
        assertEquals(DefaultBroker.DEFAULT_MIN_COMMISSION, b.minCommission(), 0.0);

        // 小额：佣金 1000×0.025%=0.25 低于最低 5 元 → 按 5 元。
        assertEquals(6.01, b.buyFee(1_000), 1e-9,
            "买费 = 最低佣金5 + 过户0.01 + 滑点1");
        assertEquals(6.51, b.sellFee(1_000), 1e-9,
            "卖费 = 印花税0.5 + 最低佣金5 + 过户0.01 + 滑点1");

        // 佣金临界点：20000×0.025%=5 元（等于最低佣金）。
        assertEquals(25.20, b.buyFee(20_000), 1e-9,
            "买费 = 佣金5 + 过户0.2 + 滑点20");
        assertEquals(35.20, b.sellFee(20_000), 1e-9,
            "卖费 = 印花税10 + 佣金5 + 过户0.2 + 滑点20");

        // 大额：佣金按比例，超过最低值。
        assertEquals(1260.0, b.buyFee(1_000_000), 1e-9,
            "买费 = 佣金250 + 过户10 + 滑点1000");
        assertEquals(1760.0, b.sellFee(1_000_000), 1e-9,
            "卖费 = 印花税500 + 佣金250 + 过户10 + 滑点1000");
        assertEquals(500.0, b.sellFee(1_000_000) - b.buyFee(1_000_000), 1e-9,
            "卖出印花税 0.05% 仅卖出收取");
    }

    @Test
    void zeroFeeAndTransferOnlyCompatibility() {
        // 3 参旧构造保持零费用兼容。
        var legacyZero = new DefaultBroker(0, 0, 0);
        assertEquals(0.0, legacyZero.buyFee(1_000), 1e-9);
        assertEquals(0.0, legacyZero.sellFee(1_000), 1e-9);

        // commission=0 且 minCommission=0 时佣金为 0。
        var noCommission = new DefaultBroker(0, 0, 0, 0, 0);
        assertEquals(0.0, noCommission.buyFee(1_000_000), 1e-9);
        assertEquals(0.0, noCommission.sellFee(1_000_000), 1e-9);

        // 过户费双向 0.001%（其它为 0）。
        var transferOnly = new DefaultBroker(0, 0, 0, 0.00001, 0);
        assertEquals(0.01, transferOnly.buyFee(1_000), 1e-9);
        assertEquals(0.01, transferOnly.sellFee(1_000), 1e-9);
        assertEquals(10.0, transferOnly.buyFee(1_000_000), 1e-9);
        assertEquals(10.0, transferOnly.sellFee(1_000_000), 1e-9);
    }

    @Test
    void nonPositiveAmountsYieldZeroFee() {
        var b = DefaultBroker.standard();
        assertEquals(0.0, b.buyFee(0), 0.0);
        assertEquals(0.0, b.buyFee(-100), 0.0);
        assertEquals(0.0, b.sellFee(0), 0.0);
        assertEquals(0.0, b.sellFee(-1), 0.0);
    }
}
