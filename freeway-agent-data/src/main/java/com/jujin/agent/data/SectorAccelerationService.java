package com.jujin.agent.data;

import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.db.SectorCache.SectorDay;
import com.jujin.agent.data.db.SectorCache.HeatScore;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Detects sector capital-flow anomalies using heat acceleration.
 *
 * <p>Computes per-sector heat scores over a rolling window, then calculates
 * day-over-day acceleration (Δheat) to identify sectors experiencing sudden
 * capital inflows or outflows.
 */
public final class SectorAccelerationService {

    private final SectorCache sectorCache;

    @Inject
    public SectorAccelerationService(SectorCache sectorCache) {
        this.sectorCache = sectorCache;
    }

    /**
     * A single sector's acceleration reading.
     */
    public record AccelEntry(
        String name,
        int heat,          // current heat 0-100
        int delta,         // day-over-day Δheat
        String trend,      // "加速流入" | "持续活跃" | "减速" | "退潮" | "稳定"
        double avgChange,  // average daily change%
        int consecutiveDays // consecutive days moving in same direction
    ) {}

    /**
     * Compute sector acceleration for the default concept board source.
     */
    public List<AccelEntry> analyze(int lookbackDays, int topN) {
        return analyze("eastmoney", "concept", lookbackDays, topN);
    }

    /**
     * Compute sector acceleration for a given source+type.
     */
    public List<AccelEntry> analyze(String source, String type, int lookbackDays, int topN) {
        LocalDate to = LocalDate.now();
        LocalDate from = to.minusDays(lookbackDays);
        List<SectorDay> days = sectorCache.query(source, type, from, to);
        if (days.size() < 2) return List.of();

        // Collect all sector names across the window
        var names = new ArrayList<String>();
        for (var day : days)
            for (var s : day.sectors())
                if (!names.contains(s.name())) names.add(s.name());

        // Compute heat for each sector in each day
        // dayHeats: sectorName -> [heat_d0, heat_d1, ...] (oldest first)
        Map<String, List<Integer>> dayHeats = new LinkedHashMap<>();
        for (String name : names) {
            var heats = new ArrayList<Integer>();
            for (var day : days) {
                HeatScore hs = SectorCache.computeHeat(List.of(day), name);
                heats.add(hs.heat());
            }
            dayHeats.put(name, heats);
        }

        // Compute acceleration and trend
        var results = new ArrayList<AccelEntry>();
        for (var entry : dayHeats.entrySet()) {
            String name = entry.getKey();
            List<Integer> heats = entry.getValue();
            int n = heats.size();
            int current = heats.get(n - 1);
            int previous = heats.get(n - 2);
            int delta = current - previous;

            // Compute trend: consecutive days moving in same direction
            int consecutive = 1;
            boolean upward = delta > 0;
            for (int i = n - 2; i >= 1; i--) {
                int d = heats.get(i) - heats.get(i - 1);
                if ((upward && d > 0) || (!upward && d < 0)) consecutive++;
                else break;
            }

            // Average change% across the window
            double avgChange = 0;
            for (var day : days) {
                for (var s : day.sectors()) {
                    if (name.equals(s.name())) { avgChange += s.changePct(); break; }
                }
            }
            avgChange = days.size() > 0 ? avgChange / days.size() : 0;

            String trend;
            if (delta >= 10 && current >= 50) trend = "加速流入";
            else if (delta >= 5 && upward) trend = "持续活跃";
            else if (delta <= -10) trend = "退潮";
            else if (delta < 0) trend = "减速";
            else trend = "稳定";

            results.add(new AccelEntry(name, current, delta, trend,
                Math.round(avgChange * 100.0) / 100.0, consecutive));
        }

        // Sort by |delta| descending, prioritize positive acceleration
        results.sort((a, b) -> {
            int cmp = Integer.compare(Math.abs(b.delta()), Math.abs(a.delta()));
            if (cmp != 0) return cmp;
            return Integer.compare(b.heat(), a.heat());
        });

        return results.size() <= topN ? results : results.subList(0, topN);
    }
}
