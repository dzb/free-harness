package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TickerNormalizer;
import com.jujin.agent.data.client.TickFlowClient;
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
 * Fetches daily K-line from TickFlow API (free tier).
 *
 * <p>Covers CN/US/HK markets via a single adapter.
 * Persists to KlineStore for downstream use.
 * 周/月线由日线派生（PeriodKlineDeriver），单一真源 = 日线。
 */
public final class TickFlowKLineAdapter implements SourceAdapter {

    private final TickFlowClient client;
    private final KlineStore klineStore;

    @Inject
    public TickFlowKLineAdapter(TickFlowClient client, KlineStore klineStore) {
        this.client = client;
        this.klineStore = klineStore;
    }

    @Override public String name() { return "tickflow-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        String symbol = TickerNormalizer.toTickFlow(code, market);
        var bars = client.klines(symbol, "1d", 250);
        if (bars.isEmpty()) return List.of();

        // Persist to local K-line store
        if (klineStore != null) {
            try { klineStore.upsert(bars, code, market, KlineStore.Period.DAILY); }
            catch (Exception e) { /* best-effort persist */ }
        }

        var content = DataUtils.formatKlineBars(bars, "日K线", "TickFlow", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "tickflow", 7,
            Instant.now(), code, content));
    }
}
