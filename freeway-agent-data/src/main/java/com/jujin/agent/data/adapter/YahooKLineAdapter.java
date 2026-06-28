package com.jujin.agent.data.adapter;

import com.jujin.agent.data.HkKLineClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Fetches HK K-line from Yahoo Finance v8 chart API. Persists to KlineStore. */
public final class YahooKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(YahooKLineAdapter.class);

    private final HkKLineClient client = new HkKLineClient();
    private final KlineStore klineStore;

    public YahooKLineAdapter() { this.klineStore = null; }
    public YahooKLineAdapter(KlineStore klineStore) { this.klineStore = klineStore; }

    @Override public String name() { return "yahoo-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetchHk(code, "6mo");
        if (bars.isEmpty()) return List.of();
        // Persist daily K-line to local store
        if (klineStore != null) {
            try { klineStore.upsert(bars, code, Market.HK); }
            catch (Exception e) { LOG.warn("Failed to persist HK K-line for {}: {}", code, e.getMessage()); }
        }
        var sb = new StringBuilder("日K线 (最近" + bars.size() + "条, 来源: Yahoo Finance):\n");
        for (var b : bars)
            sb.append(b.toOhlcvString()).append("\n");
        return List.of(new DataItem(DataCategory.MARKET, "kline", "yahoo", 6,
            Instant.now(), sb.toString()));
    }
}
