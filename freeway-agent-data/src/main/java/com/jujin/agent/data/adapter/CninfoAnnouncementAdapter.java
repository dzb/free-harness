package com.jujin.agent.data.adapter;

import com.jujin.agent.data.CninfoClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.AnnouncementsCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 巨潮资讯 (cninfo.com.cn) — CSRC-designated listed-company disclosure platform.
 *
 * <p>Provides full-text official announcements (annual reports, reduction notices,
 * pledge changes, lawsuits, dividends, etc.). Registered under POLICY topic
 * for consumption by LockupAnalyst, NewsAnalyst, and PolicyAnalyst.
 */
public final class CninfoAnnouncementAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(CninfoAnnouncementAdapter.class);

    private final CninfoClient client;
    private final AnnouncementsCache cache;

    @Inject
    public CninfoAnnouncementAdapter(CninfoClient client, AnnouncementsCache cache) {
        this.client = client;
        this.cache = cache;
    }

    @Override public String name() { return "cninfo-announcement"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.POLICY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var anns = client.fetch(code, 30);
        if (anns.isEmpty()) return List.of();
        // Persist to local cache
        if (cache != null) {
            try { cache.append(code, anns, LocalDate.now()); }
            catch (Exception e) { LOG.warn("AnnouncementsCache append failed for {}: {}", code, e.getMessage()); }
        }
        return List.of(new DataItem(DataCategory.POLICY, "announcement", "cninfo", 9,
            Instant.now(), code, CninfoClient.format(anns)));
    }
}
