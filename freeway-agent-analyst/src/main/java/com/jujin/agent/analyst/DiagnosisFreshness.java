package com.jujin.agent.analyst;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.AnnouncementsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.db.SectorCache;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Computes a change fingerprint for diagnosis caching.
 *
 * <p>Two components:
 * <ol>
 *   <li><b>logicHash</b> — changes when DAG, prompts, style, or config change</li>
 *   <li><b>dataFingerprint</b> — changes when new K-line, news, or announcements arrive</li>
 * </ol>
 *
 * <p>If both match a cached result from the same day, the diagnosis can be
 * served from cache without re-running the full DAG + LLM pipeline.
 */
public final class DiagnosisFreshness {

    private final KlineStore klineStore;
    private final NewsCache newsCache;
    private final AnnouncementsCache announcementsCache;
    private final SectorCache sectorCache;

    @Inject
    public DiagnosisFreshness(KlineStore klineStore, NewsCache newsCache,
                              AnnouncementsCache announcementsCache, SectorCache sectorCache) {
        this.klineStore = klineStore;
        this.newsCache = newsCache;
        this.announcementsCache = announcementsCache;
        this.sectorCache = sectorCache;
    }

    /**
     * Compute a combined change fingerprint for (code, market, investStyle).
     * Returns empty if logic hash cannot be computed.
     */
    public Optional<String> fingerprint(String code, Market market, InvestStyleProfile style,
                                         String dagJson, int debateRounds, int riskRounds) {
        String logic = logicHash(style, dagJson, debateRounds, riskRounds);
        if (logic == null) return Optional.empty();
        String data = dataFingerprint(code, market);
        return Optional.of(sha256(logic + "|" + data));
    }

    /** Hash of diagnosis logic — changes on code/config deploy. */
    String logicHash(InvestStyleProfile style, String dagJson, int debateRounds, int riskRounds) {
        if (dagJson == null) return null;
        String input = dagJson
            + "|" + style.id()
            + "|" + style.coreBelief()
            + "|" + style.decisionFrame()
            + "|" + debateRounds
            + "|" + riskRounds;
        return sha256(input);
    }

    /** Aggregate latest data dates for a stock. */
    String dataFingerprint(String code, Market market) {
        var sb = new StringBuilder();
        sb.append("kline:");
        klineStore.latestDate(code, market, KlineStore.Period.DAILY)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|news:");
        newsCache.latestDate(code)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|announce:");
        announcementsCache.latestDate(code)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|sector:");
        latestSectorDate().ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        return sb.toString();
    }

    private Optional<LocalDate> latestSectorDate() {
        Optional<LocalDate> c = sectorCache.latestDate("eastmoney", "concept");
        Optional<LocalDate> i = sectorCache.latestDate("eastmoney", "industry");
        if (c.isPresent() && i.isPresent())
            return c.get().isAfter(i.get()) ? c : i;
        return c.isPresent() ? c : i;
    }

    static String sha256(String input) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
