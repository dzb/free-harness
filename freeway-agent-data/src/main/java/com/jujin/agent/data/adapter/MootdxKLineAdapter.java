package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.MootdxClient;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Fetches daily/weekly/monthly K-line via TDX protocol (mootdx TCP). CN only. */
public final class MootdxKLineAdapter implements SourceAdapter {

    private final KlineStore klineStore;
    private final MootdxClient client;

    @Inject
    public MootdxKLineAdapter(KlineStore klineStore, MootdxClient client) {
        this.klineStore = klineStore;
        this.client = client;
    }

    @Override public String name() { return "mootdx-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var period = switch (topic) {
            case KLINE_WEEKLY -> MootdxClient.Period.WEEKLY;
            case KLINE_MONTHLY -> MootdxClient.Period.MONTHLY;
            default -> MootdxClient.Period.DAILY;
        };
        int count = topic == DataTopic.KLINE_DAILY ? 120 : 120;
        var bars = client.kline(code, period, count);
        if (bars.isEmpty()) return List.of();
        // Persist to KlineStore for downstream indicator computation
        if (klineStore != null) {
            KlineStore.Period kp = switch (topic) {
                case KLINE_WEEKLY -> KlineStore.Period.WEEKLY;
                case KLINE_MONTHLY -> KlineStore.Period.MONTHLY;
                default -> KlineStore.Period.DAILY;
            };
            try { klineStore.upsert(bars, code, market, kp); }
            catch (Exception e) { /* best-effort persist */ }
        }
        String label = topic == DataTopic.KLINE_DAILY ? "日K线" : topic == DataTopic.KLINE_WEEKLY ? "周线" : "月线";
        var subCat = topic == DataTopic.KLINE_DAILY ? "kline" : topic == DataTopic.KLINE_WEEKLY ? "weekly-kline" : "monthly-kline";
        var content = DataUtils.formatKlineBars(bars, label, "TDX/mootdx", 60);
        return List.of(new DataItem(DataCategory.MARKET, subCat, "mootdx", 8, Instant.now(), code, content));
    }
}
