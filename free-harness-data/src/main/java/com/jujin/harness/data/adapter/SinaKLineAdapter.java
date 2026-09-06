package com.jujin.harness.data.adapter;

import com.jujin.harness.data.client.UsKLineClient;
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


/** Fetches US daily K-line from Sina Finance. Persists to KlineStore. 周/月线由日线派生，不在此聚合。 */
public final class SinaKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(SinaKLineAdapter.class);

    private final UsKLineClient client;
    private final KlineStore klineStore;

    @Inject
    public SinaKLineAdapter(UsKLineClient client, KlineStore klineStore) {
        this.client = client; this.klineStore = klineStore;
    }

    @Override public String name() { return "sina-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.US); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var daily = client.fetch(code, 250);
        if (daily.isEmpty()) return List.of();
        // Persist daily K-line to local store
        if (klineStore != null) {
            try {
                klineStore.upsert(daily, code, Market.US);
                // 周/月线由日线推算（单一真源 = 日线）
                com.jujin.harness.data.db.PeriodKlineDeriver.derive(klineStore, code, Market.US,
                    java.time.LocalDate.now().minusDays(
                        com.jujin.harness.data.db.PeriodKlineDeriver.INCREMENTAL_WINDOW_DAYS),
                    java.time.LocalDate.now());
            } catch (Exception e) { LOG.warn("Failed to persist US K-line for {}: {}", code, e.getMessage()); }
        }
        var content = DataUtils.formatKlineBars(daily, "日K线", "Sina Finance", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "sina", 6,
            Instant.now(), code, content));
    }
}
