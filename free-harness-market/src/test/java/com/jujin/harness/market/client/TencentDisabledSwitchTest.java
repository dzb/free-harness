package com.jujin.harness.market.client;

import com.jujin.harness.market.collect.CollectSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** collect.tencent.disabled：打开后报价/K线跳过腾讯，便于验证"非首选源"降级。 */
class TencentDisabledSwitchTest {

    @AfterEach
    void reset() {
        CollectSettings.setTencentDisabled(false);
    }

    @Test
    void defaultIsEnabled() {
        assertFalse(CollectSettings.tencentDisabled(), "默认不禁用腾讯");
    }

    @Test
    void disabledQuotesSkipTencent() throws Exception {
        CollectSettings.setTencentDisabled(true);
        var client = new TencentQuoteClient();
        assertNull(client.fetchOne("600519"), "禁用后单码报价直接返回 null（走新浪兜底）");
        assertTrue(client.fetch(java.util.List.of("600519", "000333")).isEmpty(),
            "禁用后批量报价返回空（走本地兜底）");
    }

    @Test
    void disabledKlineSkipsTencent() {
        CollectSettings.setTencentDisabled(true);
        var client = new TencentKLineClient();
        assertTrue(client.fetchDay("600519", LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1))
            .isEmpty(), "禁用后 K 线直接返回空，不触网");
    }
}
