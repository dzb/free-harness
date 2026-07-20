package com.jujin.agent.data.adapter;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.SignalDataClient;
import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Covers dragon tiger, consensus, concept blocks, industry ranking, hot stocks. */
public final class SignalDataAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(SignalDataAdapter.class);
    private final SignalDataClient client;
    private final ConsensusCache consensusCache;

    @Inject
    public SignalDataAdapter(SignalDataClient client, ConsensusCache consensusCache) {
        this.client = client;
        this.consensusCache = consensusCache;
    }

    @Override public String name() { return "eastmoney-signals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.SIGNALS, DataTopic.INDUSTRY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var items = new ArrayList<DataItem>();
        var now = Instant.now();
        switch (topic) {
            case SIGNALS -> {
                try {
                    var lhb = client.fetchDragonTigerBoard(code, 30);
                    if (!lhb.isEmpty()) items.add(new DataItem(DataCategory.FLOW, "dragon-tiger",
                        "eastmoney", 6, now, code, SignalDataClient.formatDragonTiger(lhb)));
                } catch (Exception e) {
                    LOG.debug("Sub-source failed: {}", e.getMessage());
                }
                try {
                    var eps = client.fetchConsensus(code);
                    if (!eps.isEmpty()) {
                        // Persist to local cache
                        if (consensusCache != null) {
                            try {
                                var records = eps.stream()
                                    .map(e -> new ConsensusCache.ConsensusRecord(
                                        e.fiscalYear(), e.analystCount(),
                                        e.epsAvg() != null ? e.epsAvg().doubleValue() : null,
                                        e.forwardPE() != null ? e.forwardPE().doubleValue() : null,
                                        e.peg() != null ? e.peg().doubleValue() : null))
                                    .toList();
                                consensusCache.append(code, LocalDate.now(), records);
                            } catch (Exception ce) {
                                LOG.warn("ConsensusCache append failed for {}: {}", code, ce.getMessage());
                            }
                        }
                        items.add(new DataItem(DataCategory.FUNDAMENTALS, "consensus",
                            "eastmoney", 7, now, code, SignalDataClient.formatConsensus(eps)));
                    }
                } catch (Exception e) {
                    LOG.debug("Sub-source failed: {}", e.getMessage());
                }
                try {
                    var cb = client.fetchConceptBlocks(code);
                    if (!cb.isEmpty()) items.add(new DataItem(DataCategory.CONTEXT, "concept",
                        "eastmoney", 5, now, code, SignalDataClient.formatBlocks(cb)));
                } catch (Exception e) {
                    LOG.debug("Sub-source failed: {}", e.getMessage());
                }
            }
            case INDUSTRY -> {
                try {
                    var ir = client.fetchIndustryRanking();
                    if (!ir.isEmpty()) items.add(new DataItem(DataCategory.CONTEXT, "industry",
                        "eastmoney", 6, now, code, SignalDataClient.formatIndustryRanking(ir)));
                } catch (Exception e) {
                    LOG.debug("Sub-source failed: {}", e.getMessage());
                }
                try {
                    var hs = client.fetchHotStocks();
                    if (!hs.isEmpty()) items.add(new DataItem(DataCategory.CONTEXT, "hot-stocks",
                        "eastmoney", 5, now, code, SignalDataClient.formatHotStocks(hs)));
                } catch (Exception e) {
                    LOG.debug("Sub-source failed: {}", e.getMessage());
                }
            }
        }
        return items;
    }
}
