package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import com.jujin.harness.market.Market;

import static org.junit.jupiter.api.Assertions.*;

/** 运行绑定的持久化投影：只存简单值，重启时按 code 重建快照。 */
class ChatRunStateTest {

    @Test
    void serializeDropsRuntimeObjectsAndStoresMarketAsName() {
        var run = new LinkedHashMap<String, Object>();
        run.put("market", Market.CN);
        run.put("code", "600519");
        run.put("account", "default");
        run.put("userId", "local");
        run.put("session", new Object());
        run.put("nullValue", null);

        var saved = ChatRunState.serialize(run);
        assertEquals("CN", saved.get("market"));
        assertEquals("600519", saved.get("code"));
        assertEquals("default", saved.get("account"));
        assertEquals("local", saved.get("userId"));
        assertFalse(saved.containsKey("session"));
        assertFalse(saved.containsKey("nullValue"));
    }

    @Test
    void restoreRebuildsMarketEnumWithoutDataStore() {
        var restored = ChatRunState.restore(Map.of(
            "market", "CN", "code", "600519", "account", "default", "userId", "local"), null);
        assertEquals(Market.CN, restored.get("market"));
        assertEquals("600519", restored.get("code"));
        assertEquals("default", restored.get("account"));
        assertFalse(restored.containsKey("session"), "无 dataStore 时不伪造快照");
    }

    @Test
    void restoreDefaultsMissingOrInvalidMarketToCn() {
        assertEquals(Market.CN,
            ChatRunState.restore(Map.of("market", "not-a-market"), null).get("market"));
        assertEquals(Market.CN,
            ChatRunState.restore(Map.of(), null).get("market"));
        assertEquals(Market.CN,
            ChatRunState.restore(null, null).get("market"));
    }
}
