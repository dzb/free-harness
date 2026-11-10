package com.jujin.harness.market.adapter;

import com.jujin.harness.market.client.EmRateLimiter;
import com.jujin.harness.market.client.SignalDataClient;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 个股概念板块归属适配器 — 东财 slist 端点。
 *
 * <p>替代已废的 {@code FuyaoDataAdapter}（同花顺 Fuyao API 404）。
 * 使用 {@link SignalDataClient#fetchConceptBlocks}（push2.eastmoney.com/api/qt/slist/get, spt=1）。
 *
 * <p>返回每个股票所属的概念板块标签，用于行业集中度控制和概念热度分析。
 */
public final class ConceptBlocksAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(ConceptBlocksAdapter.class);

    private final SignalDataClient client;

    @Inject
    public ConceptBlocksAdapter(SignalDataClient client) {
        this.client = client;
    }

    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SIGNALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }
    @Override public String name() { return "eastmoney-concept-blocks"; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        try {
            // 限流由 fetchConceptBlocks 内部统一执行（EmRateLimiter），此处不再重复 acquire
            var blocks = client.fetchConceptBlocks(code);
            if (blocks.isEmpty()) return List.of();
            var tags = blocks.stream().map(SignalDataClient.ConceptBlock::name).toList();
            var content = "概念板块: " + String.join(", ", tags);
            return List.of(new DataItem(DataCategory.CONTEXT, "concept-blocks",
                name(), 7, Instant.now(), code, content));
        } catch (Exception e) {
            LOG.debug("ConceptBlocksAdapter failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }
}
