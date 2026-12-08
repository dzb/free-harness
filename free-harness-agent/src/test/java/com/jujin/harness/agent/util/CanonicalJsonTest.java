package com.jujin.harness.agent.util;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;

import com.jujin.freeway.commons.json.JsonUtils;

import static org.junit.jupiter.api.Assertions.*;

/** 稳定 JSON：键序无关、数组保序、JsonObject/Map 等价。 */
class CanonicalJsonTest {

    @Test
    void mapKeyOrderIsIrrelevant() {
        var a = new LinkedHashMap<String, Object>();
        a.put("a", 1);
        a.put("b", List.of(1, 2));
        var b = new LinkedHashMap<String, Object>();
        b.put("b", List.of(1, 2));
        b.put("a", 1);
        assertEquals(CanonicalJson.of(a), CanonicalJson.of(b));
    }

    @Test
    void arrayOrderMatters() {
        assertNotEquals(CanonicalJson.of(List.of(1, 2)), CanonicalJson.of(List.of(2, 1)));
    }

    @Test
    void jsonObjectMatchesPlainMap() {
        var json = JsonUtils.parseObject("{\"b\":2,\"a\":{\"y\":1,\"x\":0}}");
        var map = new LinkedHashMap<String, Object>();
        map.put("a", java.util.Map.of("x", 0, "y", 1));
        map.put("b", 2);
        assertEquals(CanonicalJson.of(map), CanonicalJson.of(json));
    }

    @Test
    void handlesNullAndEscaping() {
        assertEquals("null", CanonicalJson.of(null));
        assertTrue(CanonicalJson.of("a\n\"b\"").contains("\\n"));
        assertTrue(CanonicalJson.of("a\n\"b\"").contains("\\\""));
    }
}
