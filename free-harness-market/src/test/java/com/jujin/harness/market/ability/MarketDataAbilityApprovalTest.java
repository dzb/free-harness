package com.jujin.harness.market.ability;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketDataAbilityApprovalTest {

    @Test
    void sessionRefreshIsReadOnlyHeavyAndAutoAllowed() {
        var a = new MarketDataAbility(null, null, null);
        assertTrue(a.autoAllowHeavy("refresh_data", true));
        assertFalse(a.autoAllowHeavy("some_other_heavy", true));
    }
}
