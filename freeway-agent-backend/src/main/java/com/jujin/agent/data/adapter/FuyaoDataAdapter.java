package com.jujin.agent.data.adapter;

import com.jujin.agent.data.FuyaoClient;
import com.jujin.agent.data.Market;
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
 */
public final class FuyaoDataAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(FuyaoDataAdapter.class);

    private final FuyaoClient client;

    @Inject
    public FuyaoDataAdapter(FuyaoClient client) {
        this.client = client;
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
                // Concept sectors
                try {
                    var concepts = client.fetchConcepts(code);
                    if (!concepts.isEmpty()) {
                        items.add(new DataItem(DataCategory.CONTEXT, "concept",
                            "fuyao", 5, now, code, FuyaoClient.formatConcepts(concepts)));
                    }
                } catch (Exception e) {
                    LOG.debug("Fuyao concepts failed for {}: {}", code, e.getMessage());
                }
            }
            case INDUSTRY -> {
                // Industry sector
                try {
                    var industry = client.fetchIndustry(code);
                    if (industry != null) {
                        items.add(new DataItem(DataCategory.CONTEXT, "industry",
                            "fuyao", 5, now, code, FuyaoClient.formatIndustry(industry)));
                    }
                } catch (Exception e) {
                    LOG.debug("Fuyao industry failed for {}: {}", code, e.getMessage());
                }
            }
        }

        return items;
    }
}
