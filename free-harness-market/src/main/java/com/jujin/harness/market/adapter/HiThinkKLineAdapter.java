package com.jujin.harness.market.adapter;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 同花顺官方 CN 日线替补适配器（V2 源收敛：读取链 db-kline → hithink → Baidu）。
 *
 * <p>本地库缺数据（新股票/回填未覆盖）或腾讯封禁时，用官方历史日 K 兜底
 * （前复权口径，与本地 QFQ 语义一致）。cred=7（读取兜底位，不压本地库）。
 *
 * <p>无 API Key 时 {@link HiThinkClient#enabled()} 为 false，直接返回空。
 */
public final class HiThinkKLineAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(HiThinkKLineAdapter.class);

    private final HiThinkClient client;

    @Inject
    public HiThinkKLineAdapter(HiThinkClient client) {
        this.client = client;
    }

    @Override public String name() { return "hithink-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        if (topic != DataTopic.KLINE_DAILY || !client.enabled()) return List.of();
        try {
            LocalDate from = com.jujin.harness.market.TimeUtils.nowCn().minusDays(420); // ~2 年窗口（动量/52周计算够用）
            var bars = client.historical(code, from, com.jujin.harness.market.TimeUtils.nowCn(), "forward");
            if (bars.isEmpty()) return List.of();
            var sb = new StringBuilder("同花顺官方前复权日K (" + bars.size() + " 根):\n");
            for (var b : bars) {
                sb.append(b.date()).append(" O:").append(fmt(b.open()))
                  .append(" H:").append(fmt(b.high())).append(" L:").append(fmt(b.low()))
                  .append(" C:").append(fmt(b.close())).append(" V:").append(fmt(b.volume()))
                  .append("\n");
            }
            return List.of(new DataItem(DataCategory.MARKET, "daily-kline", "hithink", 7,
                Instant.now(), code, sb.toString()));
        } catch (Exception e) {
            LOG.debug("hithink kline failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    private static String fmt(Double v) {
        return v == null ? "-" : String.valueOf(v);
    }
}
