package com.jujin.harness.market.adapter;
import com.jujin.harness.market.collector.DataCollector;

import com.jujin.harness.market.client.BaiduKLineClient;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.store.KlineStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.service.DataService;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Fetches CN daily K-line from Baidu Finance (股市通). 只读数据源 — 不落库。 */
public final class BaiduKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(BaiduKLineAdapter.class);

    private final BaiduKLineClient client;

    @Inject
    public BaiduKLineAdapter(BaiduKLineClient client) {
        this.client = client;
    }

    @Override public String name() { return "baidu-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = client.fetch(code);
        if (bars.isEmpty()) return List.of();
        // 不落库：CN 日线唯一写入方为 DataCollector/DataService 经 BaiduKLineClient 的结构化直写
        // （同一数据源，避免适配器内部与采集路径并发 MERGE 竞争）。
        var content = DataUtils.formatKlineBars(bars, "日K线", "Baidu Finance", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "baidu", 7,
            Instant.now(), code, content));
    }
}
