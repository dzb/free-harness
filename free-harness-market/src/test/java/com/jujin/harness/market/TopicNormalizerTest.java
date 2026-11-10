package com.jujin.harness.market;

import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * TopicNormalizer 多源合并/去重/credibility 择优逻辑。
 */
class TopicNormalizerTest {

    private static DataItem item(DataTopic topic, String source, int cred, String content) {
        DataCategory cat = switch (topic) {
            case NEWS -> DataCategory.NEWS;
            case KLINE_DAILY -> DataCategory.MARKET;
            default -> DataCategory.MARKET;
        };
        return new DataItem(cat, "sub", source, cred, Instant.now(), "600519", content);
    }

    @Test
    void newsDedupsByLineAndKeepsMaxCredibility() {
        var a = item(DataTopic.NEWS, "eastmoney", 6,
            "公司发布半年报\n业绩超预期\n财联社: 快讯\n");
        var b = item(DataTopic.NEWS, "cailian", 9,
            "业绩超预期\n研报上调评级\n雪球: 讨论\n");
        var merged = TopicNormalizer.normalize(DataTopic.NEWS, List.of(a, b));
        assertEquals(9, merged.credibility(), "credibility 取最大值");
        assertTrue(merged.content().contains("公司发布半年报"));
        assertTrue(merged.content().contains("业绩超预期"));
        assertTrue(merged.content().contains("研报上调评级"));
        assertFalse(merged.content().contains("财联社: 快讯"), "应过滤平台来源行");
        assertFalse(merged.content().contains("雪球: 讨论"), "应过滤平台来源行");
    }

    @Test
    void klineMergesByDatePreferringHigherCredibility() {
        String day1 = "2026-08-10 O:1.0 H:1.1 L:0.9 C:1.05 V:100";
        String day2a = "2026-08-11 O:2.0 H:2.1 L:1.9 C:2.05 V:200"; // low cred
        String day2b = "2026-08-11 O:9.0 H:9.1 L:8.9 C:9.05 V:900"; // high cred
        var low = item(DataTopic.KLINE_DAILY, "sina", 5, day1 + "\n" + day2a + "\n");
        var high = item(DataTopic.KLINE_DAILY, "tencent", 9, day2b + "\n");

        var merged = TopicNormalizer.normalize(DataTopic.KLINE_DAILY, List.of(low, high));
        assertTrue(merged.content().contains("O:1.0"), "低 cred 独占日期应保留");
        assertTrue(merged.content().contains("O:9.0"), "重复日期应取高 cred 源");
        assertFalse(merged.content().contains("O:2.0"), "重复日期低 cred 行应被覆盖");
        assertEquals(9, merged.credibility());
    }

    @Test
    void mergeFirstPicksHighestCredibilityNonBlank() {
        var a = item(DataTopic.QUOTE, "sina", 5, "价格 10.5");
        var b = item(DataTopic.QUOTE, "tencent", 9, "价格 10.8");
        var c = item(DataTopic.QUOTE, "empty", 3, "");
        var merged = TopicNormalizer.normalize(DataTopic.QUOTE, List.of(a, c, b));
        assertTrue(merged.content().contains("10.8"), "取最高 credibility 非空内容");
        assertEquals(9, merged.credibility());
    }

    @Test
    void emptyInputProducesEmptyItem() {
        var merged = TopicNormalizer.normalize(DataTopic.NEWS, List.of());
        assertTrue(merged.content().isBlank());
        assertEquals(0, merged.credibility());
    }
}
