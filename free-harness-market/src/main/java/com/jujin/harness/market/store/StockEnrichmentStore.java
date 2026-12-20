package com.jujin.harness.market.store;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.store.db.DbWriteGate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 股票富化当前快照（行业 + 概念标签）— 原 {@code cache/stock_info.jsonl} 的结构化真源。
 *
 * <p>分类历史（按生效日回放）由 {@link IndustryHistoryStore} 承载；
 * 旧 JSONL 仅在表空时由 {@code StockInfoEnricher} 一次性导入。
 */
public final class StockEnrichmentStore {

    private static final Logger LOG = LoggerFactory.getLogger(StockEnrichmentStore.class);

    public static final String TABLE = "stock_enrichment";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    market       CHAR(2)    NOT NULL,\n"
        + "    code         CHAR(6)    NOT NULL,\n"
        + "    industry     TEXT,\n"
        + "    concept_tags TEXT,\n"
        + "    enriched_at  TEXT,\n"
        + "    updated_at   TIMESTAMP  DEFAULT CURRENT_TIMESTAMP,\n"
        + "    PRIMARY KEY (market, code)\n"
        + ")";

    public record Entry(String code, String industry, List<String> conceptTags, Instant enrichedAt) {}

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @com.jujin.freeway.ioc.annotation.Inject
    public StockEnrichmentStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        db.execute(DDL);
    }

    public Optional<Entry> get(String code, Market market) {
        if (analytics != null) {
            try {
                var e = analytics.enrichment(code, market);
                if (e != null) return e;
            } catch (Exception e) {
                LOG.warn("StockEnrichmentStore analytics get failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        try {
            var rows = db.query("SELECT code, industry, concept_tags, enriched_at FROM " + TABLE
                    + " WHERE market = :m AND code = :c", market.name(), code)
                .list(Row.class);
            if (rows.isEmpty()) return Optional.empty();
            return Optional.of(toEntry(rows.get(0)));
        } catch (Exception e) {
            LOG.debug("StockEnrichmentStore.get failed for {}: {}", code, e.getMessage());
            return Optional.empty();
        }
    }

    public Map<String, Entry> loadAll(Market market) {
        if (analytics != null) {
            try {
                var all = analytics.enrichmentAll(market);
                if (all != null) return all;
            } catch (Exception e) {
                LOG.warn("StockEnrichmentStore analytics loadAll failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        var out = new LinkedHashMap<String, Entry>();
        try {
            for (var r : db.query("SELECT code, industry, concept_tags, enriched_at FROM " + TABLE
                    + " WHERE market = :m ORDER BY code", market.name()).list(Row.class)) {
                var e = toEntry(r);
                if (e.code() != null) out.put(e.code(), e);
            }
        } catch (Exception e) {
            LOG.warn("StockEnrichmentStore.loadAll failed: {}", e.getMessage());
        }
        return out;
    }

    public int count(Market market) {
        if (analytics != null) {
            try {
                var c = analytics.countEnrichment(market);
                if (c != null) return c;
            } catch (Exception e) {
                LOG.warn("StockEnrichmentStore analytics count failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        try {
            var row = db.query("SELECT COUNT(*) c FROM " + TABLE + " WHERE market = :m",
                market.name()).one(Row.class);
            return row.map(r -> r.asInt("c")).orElse(0);
        } catch (Exception e) {
            return 0;
        }
    }

    public void upsert(String code, Market market, String industry, List<String> conceptTags,
                       Instant enrichedAt) {
        if (code == null || code.isBlank()) return;
        DbWriteGate.LOCK.lock();
        try {
            db.execute("INSERT INTO " + TABLE
                    + " (market, code, industry, concept_tags, enriched_at, updated_at)"
                    + " VALUES (:m, :c, :i, :t, :e, :u)"
                    + " ON CONFLICT(market, code) DO UPDATE SET"
                    + " industry = excluded.industry,"
                    + " concept_tags = excluded.concept_tags,"
                    + " enriched_at = excluded.enriched_at,"
                    + " updated_at = excluded.updated_at",
                market.name(), code,
                industry != null ? industry : "",
                tagsJson(conceptTags),
                enrichedAt != null ? enrichedAt.toString() : Instant.now().toString(),
                Instant.now().toString());
        } catch (Exception e) {
            LOG.warn("StockEnrichmentStore.upsert failed for {}: {}", code, e.getMessage());
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    /** 分类数据指纹材料（按 code 排序，供分析缓存键失效判定）。 */
    public String fingerprintMaterial(Market market) {
        var sb = new StringBuilder();
        for (var e : loadAll(market).values()) {
            sb.append(e.code()).append('|')
                .append(e.industry() != null ? e.industry() : "").append('|')
                .append(tagsJson(e.conceptTags())).append('|')
                .append(e.enrichedAt() != null ? e.enrichedAt() : "").append('\n');
        }
        return sb.toString();
    }

    private static Entry toEntry(Row r) {
        Instant at = null;
        String raw = r.asString("enriched_at");
        if (raw != null && !raw.isBlank()) {
            try {
                at = Instant.parse(raw);
            } catch (Exception ignored) { }
        }
        return new Entry(r.asString("code"), r.asString("industry"),
            parseTags(r.asString("concept_tags")), at);
    }

    static List<String> parseTags(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonArray arr = JsonUtils.parseArray(json);
            if (arr == null) return List.of();
            var tags = new ArrayList<String>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                String t = arr.getString(i);
                if (t != null) tags.add(t);
            }
            return List.copyOf(tags);
        } catch (Exception e) {
            return List.of();
        }
    }

    static String tagsJson(List<String> tags) {
        return JsonUtils.toJson(tags == null ? List.of() : tags);
    }
}
