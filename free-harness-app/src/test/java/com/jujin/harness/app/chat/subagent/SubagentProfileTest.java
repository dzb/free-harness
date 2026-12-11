package com.jujin.harness.app.chat.subagent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 子代理画像：只读能力组、无递归委派、写工具被 deny。 */
class SubagentProfileTest {

    @Test
    void specSelectsOnlyReadOnlyAbilitiesWithoutSubagentItself() {
        assertEquals(List.of("quotes", "market-data", "fundamentals", "web-research",
            "diagnosis-history", "research-reports", "macro", "moneyflow", "data-router"),
            SubagentProfile.SPEC.abilityIds());
        assertFalse(SubagentProfile.SPEC.abilityIds().contains("subagent"),
            "子代理由此禁止递归委派");
        assertFalse(SubagentProfile.SPEC.abilityIds().contains("goal"));
        assertFalse(SubagentProfile.SPEC.abilityIds().contains("loop"));
    }

    @Test
    void writeToolsAreDenied() {
        for (String tool : List.of("backfill_data", "ensure_data", "rebuild_periods",
                "sync_events", "audit_events", "refresh_data", "audit_price_factors",
                "reflect_diagnosis")) {
            assertTrue(SubagentProfile.SPEC.denies(tool), "写工具必须 deny: " + tool);
        }
        assertFalse(SubagentProfile.SPEC.denies("get_quote"));
        assertFalse(SubagentProfile.SPEC.denies("web_search"));
    }

    @Test
    void preambleStatesReadOnlyContract() {
        assertFalse(SubagentProfile.PREAMBLE.isBlank());
        assertTrue(SubagentProfile.PREAMBLE.contains("只读"));
        assertTrue(SubagentProfile.PREAMBLE.contains("写操作"));
    }
}
