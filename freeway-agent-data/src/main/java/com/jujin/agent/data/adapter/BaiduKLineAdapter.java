package com.jujin.agent.data.adapter;

import com.jujin.agent.data.BaiduKLineClient;
import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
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

/** Fetches CN daily K-line from Baidu Finance (股市通). Persists to KlineStore. */
public final class BaiduKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(BaiduKLineAdapter.class);

    private final BaiduKLineClient client;
    private final KlineStore klineStore;

    @Inject
    public BaiduKLineAdapter(BaiduKLineClient client, KlineStore klineStore) {
        this.client = client;
        this.klineStore = klineStore;
    }

    @Override public String name() { return "baidu-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetch(code);
        if (bars.isEmpty()) return List.of();
        // Persist to local store for backtest replay & indicator computation
        try { klineStore.upsert(bars, code, Market.CN); }
        catch (Exception e) { LOG.warn("Baidu K-line persist failed for {}: {}", code, e.getMessage()); }
        var content = DataUtils.formatKlineBars(bars, "日K线", "Baidu Finance", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "baidu", 7,
            Instant.now(), code, content));
    }
}
