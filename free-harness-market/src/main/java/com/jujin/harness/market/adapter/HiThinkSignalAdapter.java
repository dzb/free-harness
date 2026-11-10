package com.jujin.harness.market.adapter;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 同花顺官方 SIGNALS 增强适配器 — 龙虎榜（机构/游资净额、上榜原因）
 * + 当日异动分析 + 涨停池（连板数/涨停原因/封单）+ 热股榜（热度排名）。
 *
 * <p>与 {@code eastmoney-signals}（东财 push2）并行采集、按可信度合并：
 * 本适配器 cred=8 高于东财 dragon-tiger 的 6，正常时游资分析师
 * （AnalystHotMoney）消费到的是同花顺官方结构化榜单；hithink 失败时
 * DataFeed 自动熔断并回退东财。
 *
 * <p>无 API Key 时 {@link HiThinkClient#enabled()} 为 false，直接返回空，
 * 不影响现有链路。限流默认 2s/请求（实测默认配额对短时突发敏感）；
 * 单次 SIGNALS 采集 = 4 个官方请求（龙虎榜/异动/涨停池/热榜），各子源
 * 独立 try-catch 隔离，失败不互相拖累。
 */
public final class HiThinkSignalAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(HiThinkSignalAdapter.class);

    private final HiThinkClient client;

    @Inject
    public HiThinkSignalAdapter(HiThinkClient client) {
        this.client = client;
    }

    @Override public String name() { return "hithink-signals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SIGNALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        if (topic != DataTopic.SIGNALS || !client.enabled()) return List.of();
        var now = Instant.now();
        var parts = new ArrayList<String>();
        try {
            var board = client.dragonTiger("all");
            String text = HiThinkClient.formatDragonTiger(board);
            if (!text.isBlank()) parts.add(text);
        } catch (Exception e) {
            LOG.debug("hithink dragon-tiger failed for {}: {}", code, e.getMessage());
        }
        try {
            var anomalies = client.anomalyByStocks(List.of(code));
            String text = HiThinkClient.formatAnomalies(anomalies);
            if (!text.isBlank()) parts.add(text);
        } catch (Exception e) {
            LOG.debug("hithink anomaly failed for {}: {}", code, e.getMessage());
        }
        try {
            // 涨停池 — 连板数/涨停原因/封单金额（游资/情绪面核心信号）
            var pool = client.limitUpPool(1, 20);
            String text = HiThinkClient.formatLimitPool(pool);
            if (!text.isBlank()) parts.add(text);
        } catch (Exception e) {
            LOG.debug("hithink limit-up pool failed for {}: {}", code, e.getMessage());
        }
        try {
            // 热股榜 — 市场热度排名（24h 榜）
            var hot = client.hotStockList("day");
            String text = HiThinkClient.formatHotStocks(hot);
            if (!text.isBlank()) parts.add(text);
        } catch (Exception e) {
            LOG.debug("hithink hot-stock list failed for {}: {}", code, e.getMessage());
        }
        if (parts.isEmpty()) return List.of();
        return List.of(new DataItem(DataCategory.FLOW, "dragon-tiger", "hithink", 8,
            now, code, String.join("\n", parts)));
    }
}
