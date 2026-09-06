package com.jujin.harness.data;

import com.jujin.harness.data.model.DataCategory;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.SourceAdapter;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * DataFeed 健康路由与多源合并逻辑（纯本地，无网络）：
 * failover、连续失败禁用、collect 按 credibility 合并、healthCheck 按市场探测。
 */
class DataFeedTest {

    static class OkAdapter implements SourceAdapter {
        final String name; final DataTopic topic; final Market market;
        final int cred; final String content;
        final AtomicInteger calls = new AtomicInteger();
        OkAdapter(String name, DataTopic topic, Market market, int cred, String content) {
            this.name = name; this.topic = topic; this.market = market; this.cred = cred; this.content = content;
        }
        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return Set.of(topic); }
        @Override public Set<Market> markets() { return Set.of(market); }
        @Override public List<DataItem> fetch(DataTopic t, String code, Market m) {
            calls.incrementAndGet();
            return List.of(new DataItem(DataCategory.MARKET, "sub", name, cred, Instant.now(), code, content));
        }
    }

    static class BoomAdapter implements SourceAdapter {
        final String name; final DataTopic topic; final Market market;
        final AtomicInteger calls = new AtomicInteger();
        BoomAdapter(String name, DataTopic topic, Market market) {
            this.name = name; this.topic = topic; this.market = market;
        }
        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return Set.of(topic); }
        @Override public Set<Market> markets() { return Set.of(market); }
        @Override public List<DataItem> fetch(DataTopic t, String code, Market m) throws Exception {
            calls.incrementAndGet();
            throw new IOException("source down");
        }
    }

    @Test
    void fetchFailsOverToNextWorkingAdapter() {
        var a = new BoomAdapter("boom", DataTopic.QUOTE, Market.CN);
        var b = new OkAdapter("ok", DataTopic.QUOTE, Market.CN, 7, "price 10");
        var feed = new DataFeed(List.of(a, b));

        var items = feed.fetch(DataTopic.QUOTE, "600519", Market.CN);
        assertEquals(1, items.size());
        assertTrue(items.get(0).content().contains("price 10"));
        assertEquals(1, a.calls.get(), "故障适配器被调用一次后让位");
    }

    @Test
    void adapterDisabledAfterThreeConsecutiveFailures() {
        var a = new BoomAdapter("boom", DataTopic.QUOTE, Market.CN);
        var feed = new DataFeed(List.of(a));

        feed.fetch(DataTopic.QUOTE, "600519", Market.CN);
        feed.fetch(DataTopic.QUOTE, "600519", Market.CN);
        feed.fetch(DataTopic.QUOTE, "600519", Market.CN);
        assertEquals(3, a.calls.get());

        assertTrue(feed.fetch(DataTopic.QUOTE, "600519", Market.CN).isEmpty(), "禁用后不再调用");
        assertEquals(3, a.calls.get(), "第 4 次 fetch 应跳过已禁用适配器");

        var h = (Map<?, ?>) feed.adapterHealth().get("boom");
        assertEquals(false, h.get("enabled"));
        assertEquals(3, h.get("failures"));
    }

    @Test
    void collectMergesByCredibility() {
        var low = new OkAdapter("low", DataTopic.QUOTE, Market.CN, 5, "price 10");
        var high = new OkAdapter("high", DataTopic.QUOTE, Market.CN, 9, "price 12");
        var feed = new DataFeed(List.of(low, high));

        var merged = feed.collect(DataTopic.QUOTE, "600519", Market.CN);
        assertTrue(merged.content().contains("price 12"), "QUOTE 合并应取高 credibility 源");
        assertEquals(9, merged.credibility());
        // 两个匹配适配器都会被并行调用
        assertEquals(1, low.calls.get());
        assertEquals(1, high.calls.get());
    }

    @Test
    void healthCheckProbesActualMarkets() {
        var us = new OkAdapter("us-ok", DataTopic.QUOTE, Market.US, 7, "us price");
        var cn = new BoomAdapter("cn-boom", DataTopic.QUOTE, Market.CN);
        var feed = new DataFeed(List.of(us, cn));

        var hc = feed.healthCheck();
        @SuppressWarnings("unchecked")
        var q = (Map<String, Object>) hc.get("QUOTE");
        assertEquals(true, q.get("registered"));
        assertEquals(true, q.get("available"), "US 适配器健康，即使 CN 探测失败整体仍应 available");
        // 未注册的 topic 应报告 registered=false
        assertEquals(false, ((Map<?, ?>) hc.get("SENTIMENT")).get("registered"));
    }

    @Test
    void collectWithNoMatchingAdaptersReturnsEmpty() {
        var feed = new DataFeed(List.of());
        var item = feed.collect(DataTopic.QUOTE, "600519", Market.CN);
        assertTrue(item.content().isBlank());
    }
}
