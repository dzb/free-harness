package com.jujin.agent.analysis;

import com.jujin.agent.analysis.analyst.*;

import java.util.List;
import java.util.List;

/**
 * Canonical analyst role registry — each analyst class owns its own role/label.
 *
 * <p>QualityGate, BullBearDebate, etc. iterate {@link #ALL} instead of
 * hardcoding role name arrays. To add an analyst, implement {@link Analyst}
 * and add its entry here.
 */
public final class AnalystRegistry {

    private AnalystRegistry() {}

    public record Entry(String role, String label) {}

    public static final List<Entry> ALL = List.of(
        e(MarketAnalyst.ROLE,       MarketAnalyst.LABEL),
        e(FundamentalsAnalyst.ROLE, FundamentalsAnalyst.LABEL),
        e(SentimentAnalyst.ROLE,    SentimentAnalyst.LABEL),
        e(NewsAnalyst.ROLE,         NewsAnalyst.LABEL),
        e(PolicyAnalyst.ROLE,       PolicyAnalyst.LABEL),
        e(LockupAnalyst.ROLE,       LockupAnalyst.LABEL),
        e(HotMoneyAnalyst.ROLE,     HotMoneyAnalyst.LABEL)
    );

    private static Entry e(String role, String label) {
        return new Entry(role, label);
    }
}
