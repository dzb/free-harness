package com.jujin.harness.market.adapter;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 同花顺官方 CN 行情替补适配器（V2 源收敛：主=腾讯，替补=hithink）。
 *
 * <p>腾讯挂掉/熔断时 CN QUOTE 不再裸奔（此前 CN 行情只有腾讯一个适配器）。
 * cred=8 高于腾讯 6 — 并行采集时 hithink 数据胜出；失败时 DataFeed
 * 熔断语义已区分限流（RateLimitedException 不计数）。
 *
 * <p>无 API Key 时 {@link HiThinkClient#enabled()} 为 false，直接返回空，
 * 不影响现有链路。
 */
public final class HiThinkQuoteAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(HiThinkQuoteAdapter.class);

    private final HiThinkClient client;

    @Inject
    public HiThinkQuoteAdapter(HiThinkClient client) {
        this.client = client;
    }

    @Override public String name() { return "hithink-quote"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.QUOTE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        if (topic != DataTopic.QUOTE || !client.enabled()) return List.of();
        try {
            var snapshots = client.pricesSnapshot(List.of(code));
            if (snapshots.isEmpty()) return List.of();
            var s = snapshots.get(0);
            if (s.lastPrice() == null) return List.of();
            String content = "同花顺官方行情: 最新=%s 涨跌幅=%s%% 开=%s 高=%s 低=%s 昨收=%s 量=%s 额=%s"
                .formatted(s.lastPrice(), fmt(s.changePct()), fmt(s.openPrice()),
                    fmt(s.highPrice()), fmt(s.lowPrice()), fmt(s.prevPrice()),
                    fmt(s.volume()), fmt(s.turnover()));
            return List.of(new DataItem(DataCategory.MARKET, "quote", "hithink", 8,
                Instant.now(), code, content));
        } catch (Exception e) {
            LOG.debug("hithink quote failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    private static String fmt(Double v) {
        return v == null ? "-" : String.valueOf(v);
    }
}
