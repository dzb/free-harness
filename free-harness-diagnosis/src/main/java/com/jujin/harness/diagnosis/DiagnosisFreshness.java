package com.jujin.harness.diagnosis;

import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.store.KlineStore;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.diagnosis.prompt.DiagnosisPrompts;
import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import com.jujin.harness.market.Market;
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
     * Compute a combined change fingerprint for (code, market, investStyle, mode).
     * Returns empty if logic hash cannot be computed.
     *
     * <p>mode 必须入指纹（审计 2026-09）：旧实现不含 mode，当日先跑 light 后跑 full
     * 会因指纹相同而直接命中 light 结果 — 付费的 full 请求拿到浅度报告且无从分辨。
     */
    public Optional<String> fingerprint(String code, Market market, InvestStyleProfile style,
                                         String mode, String dagJson,
                                         int debateRounds, int riskRounds) {
        String logic = logicHash(style, mode, dagJson, debateRounds, riskRounds);
        if (logic == null) return Optional.empty();
        String data = dataFingerprint(code, market);
        return Optional.of(sha256(logic + "|" + data));
    }

    /** Hash of diagnosis logic — changes on code/config/prompt deploy. */
    String logicHash(InvestStyleProfile style, String mode, String dagJson,
                     int debateRounds, int riskRounds) {
        if (dagJson == null) return null;
        String input = dagJson
            + "|" + style.id()
            + "|" + (mode != null ? mode : "full")
            + "|" + style.coreBelief()
            + "|" + style.decisionFrame()
            + "|" + debateRounds
            + "|" + riskRounds
            + "|" + promptHash(style);
        return sha256(input);
    }

    /**
     * Hash of the prompt text actually sent to the model for this style.
     *
     * <p>The fingerprint previously covered only the DAG JSON, so editing a prompt
     * left it unchanged and same-day requests were served a stale result produced by
     * the OLD prompt — making prompt improvements invisible until the next day.
     */
    static String promptHash(InvestStyleProfile style) {
        String id = style.id();
        String all = StyleDirectives.analystLens(id)
            + "\u0000" + StyleDirectives.argumentDiscipline()
            + "\u0000" + StyleDirectives.holdPolicy(id)
            + "\u0000" + StyleDirectives.evidenceDimensions(id)
            + "\u0000" + DiagnosisPrompts.pm(Market.CN, id)
            + "\u0000" + DiagnosisPrompts.plan(Market.CN)
            + "\u0000" + DiagnosisPrompts.trader(Market.CN);
        return sha256(all);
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
