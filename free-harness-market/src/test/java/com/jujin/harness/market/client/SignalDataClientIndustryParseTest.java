package com.jujin.harness.market.client;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 行业榜与概念板块同口径（2026-11-23）：f3 已是百分比，家数 f104+f105。
 * 行业接口本机被封，但一旦解封/换机，解析结果必须与概念一致。
 */
class SignalDataClientIndustryParseTest {

    @Test
    void parsesPercentAndCounts() {
        var root = JsonUtils.parseObject("""
            {"data":{"diff":[
              {"f3":7.74,"f104":2,"f105":3,"f124":1795406052,"f14":"半导体","f128":"600001"}
            ]}}
            """);

        var ranks = SignalDataClient.parseIndustryRanking(root);

        assertEquals(1, ranks.size());
        assertEquals(0, new BigDecimal("7.74").compareTo(ranks.get(0).changePct()),
            "f3=7.74 → changePct 7.74（百分比），不能 /100");
        assertEquals(5, ranks.get(0).stockCount(), "2 涨 + 3 跌 = 5，不是 f124 时间戳");
        assertEquals("半导体", ranks.get(0).name());
        assertEquals("600001", ranks.get(0).leadingStock());
    }

    @Test
    void missingCountsAreZero() {
        var root = JsonUtils.parseObject("""
            {"data":{"diff":[{"f3":-0.5,"f14":"安静行业"}]}}
            """);

        assertEquals(0, SignalDataClient.parseIndustryRanking(root).get(0).stockCount());
    }
}
