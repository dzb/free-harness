package com.jujin.harness.data.adapter;

import com.jujin.harness.data.client.HkKLineClient;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.model.DataCategory;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.data.model.DataTopic;
import com.jujin.harness.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/** Fetches HK K-line from Yahoo Finance v8 chart API. Persists to KlineStore. */
public final class YahooKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(YahooKLineAdapter.class);

    private final HkKLineClient client;
    private final KlineStore klineStore;

    @Inject
    public YahooKLineAdapter(HkKLineClient client, KlineStore klineStore) {
        this.client = client; this.klineStore = klineStore;
    }

    @Override public String name() { return "yahoo-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.HK); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetchHk(code, "6mo");
        if (bars.isEmpty()) return List.of();
        // Persist daily K-line to local store
        if (klineStore != null) {
            try {
                klineStore.upsert(bars, code, Market.HK);
                // 周/月线由日线推算（单一真源 = 日线）
                com.jujin.harness.data.db.PeriodKlineDeriver.derive(klineStore, code, Market.HK,
                    java.time.LocalDate.now().minusDays(
                        com.jujin.harness.data.db.PeriodKlineDeriver.INCREMENTAL_WINDOW_DAYS),
                    java.time.LocalDate.now());
            } catch (Exception e) { LOG.warn("Failed to persist HK K-line for {}: {}", code, e.getMessage()); }
        }
        var content = DataUtils.formatKlineBars(bars, "日K线", "Yahoo Finance", bars.size());
        return List.of(new DataItem(DataCategory.MARKET, "kline", "yahoo", 6,
            Instant.now(), code, content));
    }
}
