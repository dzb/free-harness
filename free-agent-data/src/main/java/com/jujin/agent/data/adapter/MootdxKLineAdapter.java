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

/** Fetches daily/weekly/monthly K-line via TDX protocol (mootdx TCP). CN only. 只读数据源 — 不落库。 */
public final class MootdxKLineAdapter implements SourceAdapter {

    private final MootdxClient client;

    @Inject
    public MootdxKLineAdapter(MootdxClient client) {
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
        // mootdx 日线仅 120 根（约 6 个月），作为 Baidu 全量日线的兜底数据源。
        // 不落库：CN 日线唯一写入方为 BaiduKLineClient 结构化直写；
        // 周/月线统一由日线派生（PeriodKlineDeriver），单一真源 = 日线。
        var bars = client.kline(code, period, 120);
        if (bars.isEmpty()) return List.of();
        String label = topic == DataTopic.KLINE_DAILY ? "日K线" : topic == DataTopic.KLINE_WEEKLY ? "周线" : "月线";
        var subCat = topic == DataTopic.KLINE_DAILY ? "kline" : topic == DataTopic.KLINE_WEEKLY ? "weekly-kline" : "monthly-kline";
        var content = DataUtils.formatKlineBars(bars, label, "TDX/mootdx", 60);
        return List.of(new DataItem(DataCategory.MARKET, subCat, "mootdx", 8, Instant.now(), code, content));
    }
}
