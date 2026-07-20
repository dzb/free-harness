package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TickerNormalizer;
import com.jujin.agent.data.TickFlowClient;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Fetches daily/weekly/monthly K-line from TickFlow API (free tier).
 *
 * <p>Covers CN/US/HK markets via a single adapter — TickFlow provides
 * native weekly and monthly bars (no client-side aggregation needed).
 * Persists to KlineStore for downstream use.
 */
public final class TickFlowKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(TickFlowKLineAdapter.class);

    private final TickFlowClient client;
    private final KlineStore klineStore;

    @Inject
    public TickFlowKLineAdapter(TickFlowClient client, KlineStore klineStore) {
        this.client = client;
        this.klineStore = klineStore;
    }

    @Override public String name() { return "tickflow-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        String period = switch (topic) {
            case KLINE_WEEKLY  -> "1w";
            case KLINE_MONTHLY -> "1M";
            default             -> "1d";
        };
        int count = topic == DataTopic.KLINE_DAILY ? 250 : 120;
        String symbol = TickerNormalizer.toTickFlow(code, market);
        var bars = client.klines(symbol, period, count);
        if (bars.isEmpty()) return List.of();

        // Persist to local K-line store
        if (klineStore != null) {
            KlineStore.Period kp = switch (topic) {
                case KLINE_WEEKLY  -> KlineStore.Period.WEEKLY;
                case KLINE_MONTHLY -> KlineStore.Period.MONTHLY;
                default             -> KlineStore.Period.DAILY;
            };
            try { klineStore.upsert(bars, code, market, kp); }
            catch (Exception e) { /* best-effort persist */ }
        }

        String label = topic == DataTopic.KLINE_DAILY ? "日K线"
            : topic == DataTopic.KLINE_WEEKLY ? "周线" : "月线";
        String subCat = topic == DataTopic.KLINE_DAILY ? "kline"
            : topic == DataTopic.KLINE_WEEKLY ? "weekly-kline" : "monthly-kline";
        var content = DataUtils.formatKlineBars(bars, label, "TickFlow", 60);
        return List.of(new DataItem(DataCategory.MARKET, subCat, "tickflow", 7,
            Instant.now(), code, content));
    }
}
