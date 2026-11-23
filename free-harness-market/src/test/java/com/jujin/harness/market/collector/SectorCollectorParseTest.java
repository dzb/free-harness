package com.jujin.harness.market.collector;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 东财概念板块解析口径（2026-11-23 实机核对）：
 * f3 已是百分比（7.74 = 7.74%），家数取 f104+f105，f124 是更新时间。
 */
class SectorCollectorParseTest {

    private static final String ITEM = """
        {"data":{"diff":[
          {"f3":7.74,"f104":2,"f105":0,"f124":1795406052,"f14":"昨日连板","f128":"600001"},
          {"f3":-1.25,"f14":"安静板块","f128":""}
        ]}}
        """;

    @Test
    void changePctIsPercentNotFraction() {
        var list = SectorCollector.parseConceptList(JsonUtils.parseObject(ITEM));

        assertEquals(2, list.size());
        assertEquals(7.74, list.get(0).changePct(), 1e-9,
            "f3=7.74 必须原样存 7.74（百分比），不能 /100");
        assertEquals(-1.25, list.get(1).changePct(), 1e-9);
    }

    @Test
    void stockCountIsUpPlusDownNotTimestamp() {
        var list = SectorCollector.parseConceptList(JsonUtils.parseObject(ITEM));

        assertEquals(2, list.get(0).stockCount(), "2 涨 + 0 跌 = 2，不能取 f124 时间戳");
        assertNotEquals(1795406052, list.get(0).stockCount());
    }

    @Test
    void missingCountFieldsFallBackToZero() {
        var list = SectorCollector.parseConceptList(JsonUtils.parseObject(ITEM));

        assertEquals(0, list.get(1).stockCount(), "缺 f104/f105 → 0 家，而不是负值/空指针");
    }

    @Test
    void sumsBothSides() {
        var root = JsonUtils.parseObject("""
            {"data":{"diff":[{"f3":1.0,"f104":31,"f105":12,"f14":"混合板块"}]}}
            """);

        assertEquals(43, SectorCollector.parseConceptList(root).get(0).stockCount());
    }
}
