package com.jujin.harness.market.adapter;

import com.jujin.harness.market.client.CninfoClient;
import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.Market;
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
            try { cache.append(code, anns, com.jujin.harness.market.TimeUtils.nowCn()); }
            catch (Exception e) { LOG.warn("AnnouncementsCache append failed for {}: {}", code, e.getMessage()); }
        }
        return List.of(new DataItem(DataCategory.POLICY, "announcement", "cninfo", 9,
            Instant.now(), code, CninfoClient.format(anns)));
    }
}
