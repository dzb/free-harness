package com.jujin.agent.data.adapter;

import com.jujin.agent.data.FuyaoClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoEnricher;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 同花顺 Fuyao concept/industry sector adapter.
 *
 * <p>Provides concept-sector tags and industry classification from 同花顺's
 * own taxonomy, which differs from East Money's concept blocks. Useful as a
 * second opinion for sector analysis — registered under CONTEXT category.
 *
 * <p><b>缓存共享</b>：通过 StockInfoEnricher 的缓存避免同一次诊断中
 * FuyaoDataAdapter 和 DataService.enrichStockInfo() 重复调用 FuyaoClient API。
 */
public final class FuyaoDataAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(FuyaoDataAdapter.class);

    private final FuyaoClient client;
    private final StockInfoEnricher enricher;

    @Inject
    public FuyaoDataAdapter(FuyaoClient client, @Inject StockInfoEnricher enricher) {
        this.client = client;
        this.enricher = enricher;
    }

    @Override public String name() { return "fuyao-sectors"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SIGNALS, DataTopic.INDUSTRY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var items = new ArrayList<DataItem>();
        var now = Instant.now();

        switch (topic) {
            case SIGNALS -> {
                // 概念板块 — 优先从 StockInfoEnricher 缓存读取
                try {
                    List<String> cachedTags = null;
                    var cached = enricher.peekCache(code);
                    if (cached != null && !cached.conceptTags().isEmpty()) {
                        cachedTags = cached.conceptTags();
                    }

                    if (cachedTags != null) {
                        if (!cachedTags.isEmpty()) {
                            var sb = new StringBuilder("=== 同花顺概念板块 ===\n");
                            for (var tag : cachedTags) sb.append("- ").append(tag).append("\n");
                            items.add(new DataItem(DataCategory.CONTEXT, "concept",
                                "fuyao", 5, now, code, sb.toString()));
                        }
                    } else {
                        var concepts = client.fetchConcepts(code);
                        if (!concepts.isEmpty()) {
                            var tagNames = concepts.stream()
                                .map(FuyaoClient.ConceptTag::name).toList();
                            enricher.putCache(code, null, tagNames);
                            items.add(new DataItem(DataCategory.CONTEXT, "concept",
                                "fuyao", 5, now, code, FuyaoClient.formatConcepts(concepts)));
                        }
                    }
                } catch (Exception e) {
                    LOG.debug("Fuyao concepts failed for {}: {}", code, e.getMessage());
                }
            }
            case INDUSTRY -> {
                // 行业板块 — 优先从 StockInfoEnricher 缓存读取
                try {
                    String cachedIndustry = null;
                    var cached = enricher.peekCache(code);
                    if (cached != null && !cached.industry().isBlank()) {
                        cachedIndustry = cached.industry();
                    }

                    if (cachedIndustry != null) {
                        if (!cachedIndustry.isBlank()) {
                            items.add(new DataItem(DataCategory.CONTEXT, "industry",
                                "fuyao", 5, now, code,
                                "=== 同花顺行业板块 ===\n- " + cachedIndustry + "\n"));
                        }
                    } else {
                        var industry = client.fetchIndustry(code);
                        if (industry != null) {
                            enricher.putCache(code, industry.name(), null);
                            items.add(new DataItem(DataCategory.CONTEXT, "industry",
                                "fuyao", 5, now, code, FuyaoClient.formatIndustry(industry)));
                        }
                    }
                } catch (Exception e) {
                    LOG.debug("Fuyao industry failed for {}: {}", code, e.getMessage());
                }
            }
        }

        return items;
    }
}
