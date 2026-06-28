package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.MootdxClient;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.KlineStore.Period;
import com.jujin.agent.data.spi.SourceAdapter;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.List;

/** Fetches weekly/monthly K-line via TDX protocol (mootdx TCP). CN only. */
public final class MootdxKLineAdapter implements SourceAdapter {

    private final KlineStore klineStore;
    private final MootdxClient client = new MootdxClient();

        public MootdxKLineAdapter(KlineStore klineStore) {
        this.klineStore = klineStore;
    }

    @Override public String name() { return "mootdx-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.WEEKLY_KLINE, DataTopic.MONTHLY_KLINE); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var period = topic == DataTopic.WEEKLY_KLINE
            ? MootdxClient.Period.WEEKLY : MootdxClient.Period.MONTHLY;
        var bars = client.kline(code, period, 120);
        if (bars.isEmpty()) return List.of();
        if (klineStore != null) {
            var kp = topic == DataTopic.WEEKLY_KLINE ? KlineStore.Period.WEEKLY : KlineStore.Period.MONTHLY;
            try { klineStore.upsert(bars, code, market, kp); }
            catch (Exception e) { /* best-effort persist */ }
        }
        String label = topic == DataTopic.WEEKLY_KLINE ? "周线" : "月线";
        var content = DataUtils.formatKlineBars(bars, label, "TDX/mootdx", 60);
        return List.of(new DataItem(DataCategory.MARKET,
            topic == DataTopic.WEEKLY_KLINE ? "weekly-kline" : "monthly-kline",
            "mootdx", 8, Instant.now(), content));
    }
}
