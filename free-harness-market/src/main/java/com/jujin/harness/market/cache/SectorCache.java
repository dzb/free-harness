package com.jujin.harness.market.cache;

import com.jujin.harness.market.DataUtils;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Date-keyed sector/industry performance cache for trend analysis.
 *
 * <p>Stores daily snapshots of sector performance (change %, stock count, leaders)
 * enabling heat and continuity analysis across time.
 *
 * <p>Files: {@code ~/.free-harness/market/sectors/{source}_{type}.jsonl}
 * <br>Examples:
 * <ul>
 *   <li>{@code market/sectors/eastmoney_concept.jsonl} — East Money concept blocks</li>
 *   <li>{@code market/sectors/eastmoney_industry.jsonl} — East Money industry ranking</li>
 *   <li>{@code market/sectors/fuyao_concept.jsonl} — 同花顺 concept tags</li>
 * </ul>
 *
 * <p>Each line: {"date":"2026-07-05","snapshot":[{"name":"...","changePct":2.5,...}]}
 */
public final class SectorCache extends JsonlCacheBase {

    /** 板块快照保留天数上限（滚动淘汰；查询窗口远小于此，历史属冷数据不入缓存）。 */
    private static final int RETAINED_DAYS = 420;

    private static final Logger LOG = LoggerFactory.getLogger(SectorCache.class);

    private final Path dir;

    /** 测试用：旧路径形状（baseDir/market/sectors），与既有测试断言对齐。 */
    public SectorCache(java.nio.file.Path baseDir) {
        this.dir = baseDir.resolve("market/sectors");
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCache() {
        this.dir = com.jujin.harness.market.DataLayout.cacheDir().resolve("sectors");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    @Override protected String cacheId() { return "sector"; }

    /**
     * A single sector entry in a daily snapshot.
     */
    public record SectorEntry(
        String name,
        double changePct,
        int stockCount,
        String leader
    ) {}

    /**
     * 记录某日板块快照 — 同日重复写入会被替换（upsert），文件每 (source,type) 一行一日期，
     * 避免 warmup/定时调度/逐股采集三条路径反复追加同一日期快照导致文件无界增长。
     *
     * @param source   e.g. "eastmoney", "fuyao"
     * @param type     e.g. "concept", "industry"
     * @param date     snapshot date
     * @param sectors  sector performance entries
     */
    public void append(String source, String type, LocalDate date, List<SectorEntry> sectors) {
        if (sectors == null || sectors.isEmpty()) return;
        var sb = new StringBuilder();
        sb.append("{\"date\":\"").append(date).append("\",\"snapshot\":[");
        for (int i = 0; i < sectors.size(); i++) {
            var s = sectors.get(i);
            if (i > 0) sb.append(",");
            sb.append("{\"name\":\"").append(DataUtils.escapeJson(s.name()))
              .append("\",\"changePct\":").append(s.changePct())
              .append(",\"stockCount\":").append(s.stockCount())
              .append(",\"leader\":\"").append(DataUtils.escapeJson(s.leader() != null ? s.leader() : "")).append("\"}");
        }
        sb.append("]}");
        upsertByDateAsync(file(source, type), date.toString(), sb.toString(), RETAINED_DAYS);
    }

    /**
     * Query sector snapshots within a date range, newest first.
     *
     * @param source  e.g. "eastmoney"
     * @param type    e.g. "concept", "industry"
     * @param from    start date (inclusive), null for earliest
     * @param to      end date (inclusive), null for latest
     * @return list of date → sectors entries
     */
    public List<SectorDay> query(String source, String type, LocalDate from, LocalDate to) {
        // 走串行读，与 upsert 重写互斥，避免读到半行/截断间隙空文件
        var result = readSerialized(() -> {
            var results = new ArrayList<SectorDay>();
            Path f = file(source, type);
            if (!Files.exists(f)) return results;
            try (var stream = Files.lines(f)) {
                var it = stream.iterator();
                boolean sawHeader = false;
                while (it.hasNext()) {
                    String line = it.next().strip();
                    if (line.isBlank()) continue;
                    if (!sawHeader && line.startsWith(SCHEMA_HEADER_PREFIX)) {
                        if (!line.equals(schemaHeader())) {
                            LOG.warn("{} schema 不匹配: {} 缓存作废（视为无数据）",
                                getClass().getSimpleName(), f.getFileName());
                            return results;
                        }
                        sawHeader = true;
                        continue;
                    }
                    try {
                        JsonObject obj = JsonUtils.parseObject(line);
                        if (obj == null) continue;
                        String ds = obj.getString("date");
                        if (ds == null) continue;
                        LocalDate d = LocalDate.parse(ds);
                        if ((from != null && d.isBefore(from)) || (to != null && d.isAfter(to)))
                            continue;
                        var snapshot = new ArrayList<SectorEntry>();
                        JsonArray arr = obj.getArray("snapshot");
                        if (arr != null) {
                            for (int i = 0; i < arr.size(); i++) {
                                JsonObject s = arr.getObject(i);
                                if (s == null) continue;
                                snapshot.add(new SectorEntry(
                                    s.getString("name"),
                                    s.getDouble("changePct") != null ? s.getDouble("changePct") : 0.0,
                                    s.getInt("stockCount") != null ? s.getInt("stockCount") : 0,
                                    s.getString("leader")
                                ));
                            }
                        }
                        results.add(new SectorDay(d, snapshot));
                    } catch (Exception e) {
                        LOG.debug("Skipping unparseable sector entry: {}", e.getMessage());
                    }
                }
            } catch (IOException e) {
                LOG.warn("SectorCache query failed for {}_{}: {}", source, type, e.getMessage());
            }
            // Newest first
            results.sort((a, b) -> b.date().compareTo(a.date()));
            return results;
        });
        return result != null ? result : List.of();
    }

    /** One day's snapshot. */
    public record SectorDay(LocalDate date, List<SectorEntry> sectors) {}

    /** Latest snapshot date for freshness detection. */
    public Optional<LocalDate> latestDate(String source, String type) {
        var result = readSerialized(() -> {
            Path f = file(source, type);
            if (!Files.exists(f)) return Optional.<LocalDate>empty();
            try (var stream = Files.lines(f)) {
                String last = stream.map(String::strip)
                    .filter(l -> !l.isBlank())
                    .reduce((first, second) -> second)
                    .orElse(null);
                if (last != null) {
                    JsonObject obj = JsonUtils.parseObject(last);
                    String ds = obj.getString("date");
                    if (ds != null) return Optional.of(LocalDate.parse(ds));
                }
            } catch (Exception ignored) {}
            return Optional.<LocalDate>empty();
        });
        return result != null ? result : Optional.empty();
    }

    private Path file(String source, String type) {
        return dir.resolve(source + "_" + type + ".jsonl");
    }

    // ── Convenience formatter for LLM/API consumption ──────────

    /**
     * Format sector trend data for analysis.
     */
    public static String formatTrend(List<SectorDay> days, int topN) {
        if (days.isEmpty()) return "暂无板块历史数据。";
        var sb = new StringBuilder("=== 板块趋势 (最近" + days.size() + "天) ===\n");
        for (var day : days) {
            sb.append("\n--- ").append(day.date()).append(" ---\n");
            var top = day.sectors().size() <= topN
                ? day.sectors()
                : day.sectors().subList(0, topN);
            for (var s : top) {
                sb.append("  %s %+.2f%% (%d只, 龙头:%s)\n".formatted(
                    s.name(), s.changePct(), s.stockCount(),
                    s.leader() != null ? s.leader() : "-"));
            }
        }
        return sb.toString();
    }

    /**
     * Compute simple heat score for a sector over a window.
     * Returns a value between 0-100 based on avg change% and frequency in top ranks.
     */
    public static HeatScore computeHeat(List<SectorDay> days, String sectorName) {
        if (days.isEmpty()) return new HeatScore(sectorName, 0, 0, 0);
        double totalChange = 0;
        int appearances = 0;
        for (var day : days) {
            for (var s : day.sectors()) {
                if (sectorName.equals(s.name())) {
                    totalChange += s.changePct();
                    appearances++;
                    break;
                }
            }
        }
        double avgChange = appearances > 0 ? totalChange / appearances : 0;
        double frequency = (double) appearances / days.size();
        // Heat = avg positive change * frequency, normalized to 0-100
        double heat = Math.min(100, Math.max(0,
            (avgChange > 0 ? avgChange * 10 : 0) * frequency));
        return new HeatScore(sectorName, (int) Math.round(heat), appearances,
            Math.round(avgChange * 100.0) / 100.0);
    }

    /** Heat score for a single sector. */
    public record HeatScore(String name, int heat, int appearanceDays, double avgChangePct) {}

    /**
     * Find the hottest sectors over a window.
     */
    public static List<HeatScore> findHottest(List<SectorDay> days, int topN) {
        if (days.isEmpty()) return List.of();
        var names = new ArrayList<String>();
        for (var day : days)
            for (var s : day.sectors())
                if (!names.contains(s.name())) names.add(s.name());
        return names.stream()
            .map(n -> computeHeat(days, n))
            .sorted((a, b) -> Integer.compare(b.heat(), a.heat()))
            .limit(topN)
            .toList();
    }
}
