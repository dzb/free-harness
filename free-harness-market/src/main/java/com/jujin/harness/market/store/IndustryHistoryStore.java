package com.jujin.harness.market.store;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.store.db.DbWriteGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分类历史（行业 + 概念标签）— 按生效日持久化，供回测/研究按 asOf 回放。
 *
 * <p>旧实现只把变化追加到 {@code stock_info_history.jsonl}；本表是该文件的结构化
 * 落库版本，支持 SQL 按日期查询、概念标签时点回放和缺失覆盖统计。历史只能从
 * 首次记录开始，无法凭空还原更早的分类归属；调用方可据 {@link #coverage()} 判断
 * 回放起点。
 */
public final class IndustryHistoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(IndustryHistoryStore.class);

    private static final String TABLE = "stock_industry_history";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    market         CHAR(2)     NOT NULL,\n"
        + "    code           CHAR(6)     NOT NULL,\n"
        + "    industry       VARCHAR(64) NOT NULL,\n"
        + "    concept_tags   TEXT,\n"
        + "    effective_date DATE        NOT NULL,\n"
        + "    source         VARCHAR(32) NOT NULL DEFAULT 'stock_info',\n"
        + "    created_at     TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,\n"
        + "    PRIMARY KEY (market, code, effective_date)\n"
        + ")";

    /** 概念标签历史版本（按生效日）。 */
    public record ConceptVersion(LocalDate effectiveDate, List<String> conceptTags) {}

    private boolean hasColumn(String table, String column) {
        for (Row r : db.query("PRAGMA table_info(" + table + ")").list(Row.class)) {
            if (column.equals(r.asString("name"))) return true;
        }
        return false;
    }

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @com.jujin.freeway.ioc.annotation.Inject
    public IndustryHistoryStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        db.execute(DDL);
        // 旧库补 concept_tags 列（SQL 迁移不参与，避免与 Store 建表顺序耦合）。
        // 用 PRAGMA 探测列存在性，不用 `SELECT … LIMIT 0` 吃异常（会打 WARN + 堆栈）。
        if (!hasColumn(TABLE, "concept_tags")) {
            try {
                db.execute("ALTER TABLE " + TABLE + " ADD COLUMN concept_tags TEXT");
                LOG.info("stock_industry_history 已补列 concept_tags");
            } catch (Exception e) {
                LOG.warn("stock_industry_history 补列 concept_tags 失败: {}", e.getMessage());
            }
        }
    }

    public void record(String code, String industry, LocalDate effectiveFrom) {
        record(Market.CN, code, industry, null, effectiveFrom);
    }

    public void record(String code, String industry, List<String> conceptTags,
                       LocalDate effectiveFrom) {
        record(Market.CN, code, industry, conceptTags, effectiveFrom);
    }

    public void record(Market market, String code, String industry, LocalDate effectiveFrom) {
        record(market, code, industry, null, effectiveFrom);
    }

    /**
     * 记录一条分类历史（同 code + effective_date 幂等合并：非空行业/非空标签覆盖，
     * 缺失字段保留旧值）。行业可为空（只有概念标签变化时）。
     */
    public void record(Market market, String code, String industry, List<String> conceptTags,
                       LocalDate effectiveFrom) {
        if (market == null || code == null || effectiveFrom == null) return;
        String ind = industry != null ? industry : "";
        List<String> tags = conceptTags != null ? conceptTags : List.of();
        if (ind.isBlank() && tags.isEmpty()) return;
        String tagsJson = conceptTags != null ? StockEnrichmentStore.tagsJson(tags) : null;
        DbWriteGate.LOCK.lock();
        try {
            // 只有标签变化（行业空）时沿用该码此前最新行业，避免新快照行把行业遮成空
            String effInd = ind;
            if (effInd.isBlank()) {
                try {
                    var prev = db.query("SELECT industry FROM " + TABLE
                            + " WHERE market = :m AND code = :c AND industry <> ''"
                            + " ORDER BY effective_date DESC LIMIT 1",
                        market.name(), code).one(Row.class);
                    if (prev.isPresent() && prev.get().asString("industry") != null) {
                        effInd = prev.get().asString("industry");
                    }
                } catch (Exception ignored) { }
            }
            db.execute("INSERT INTO " + TABLE
                    + " (market, code, industry, concept_tags, effective_date, source)"
                    + " VALUES (:m, :c, :i, :t, :d, 'stock_info')"
                    + " ON CONFLICT(market, code, effective_date) DO UPDATE SET"
                    + " industry = CASE WHEN excluded.industry <> ''"
                    + "   THEN excluded.industry ELSE " + TABLE + ".industry END,"
                    + " concept_tags = COALESCE(excluded.concept_tags, " + TABLE + ".concept_tags)",
                market.name(), code, effInd, tagsJson, effectiveFrom.toString());
        } catch (Exception e) {
            LOG.debug("IndustryHistoryStore write failed for {}@{}: {}",
                code, effectiveFrom, e.getMessage());
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    /** 返回当日生效的行业；没有记录返回 null。 */
    public String industryAt(String code, LocalDate asOf) {
        if (code == null || asOf == null) return null;
        if (analytics != null) {
            try {
                var d = analytics.industryAt(code, asOf);
                if (d != null) return d.orElse(null);
            } catch (Exception e) {
                LOG.warn("IndustryHistoryStore analytics industryAt failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        try {
            var row = db.query("SELECT industry FROM " + TABLE
                    + " WHERE market = :m AND code = :c AND effective_date <= :d"
                    + " ORDER BY effective_date DESC LIMIT 1",
                Market.CN.name(), code, asOf.toString()).one(Row.class);
            String ind = row.map(r -> r.asString("industry")).orElse(null);
            return ind == null || ind.isBlank() ? null : ind;
        } catch (Exception e) {
            return null;
        }
    }

    /** 某日全市场行业快照（每只股票取不晚于该日的最近一条）。 */
    public Map<String, String> snapshotAt(LocalDate asOf) {
        var out = new LinkedHashMap<String, String>();
        if (asOf == null) return out;
        if (analytics != null) {
            try {
                var snap = analytics.industrySnapshotAt(asOf);
                if (snap != null) return snap;
            } catch (Exception e) {
                LOG.warn("IndustryHistoryStore analytics snapshotAt failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        try {
            var rows = db.query("""
                SELECT h.code, h.industry FROM stock_industry_history h
                JOIN (SELECT code, MAX(effective_date) AS d FROM stock_industry_history
                      WHERE market = :m AND effective_date <= :day GROUP BY code) x
                  ON x.code = h.code AND x.d = h.effective_date
                WHERE h.market = :m""", Market.CN.name(), asOf.toString()).list(Row.class);
            for (var r : rows) {
                String ind = r.asString("industry");
                if (ind != null && !ind.isBlank()) out.put(r.asString("code"), ind);
            }
        } catch (Exception e) {
            LOG.debug("IndustryHistoryStore snapshot failed: {}", e.getMessage());
        }
        return out;
    }

    /** 全市场概念标签历史（含只有标签没有行业的行），按 code 分组、生效日升序。 */
    public Map<String, List<ConceptVersion>> conceptHistory(Market market) {
        var out = new LinkedHashMap<String, List<ConceptVersion>>();
        if (analytics != null) {
            try {
                var hist = analytics.industryConceptHistory(market);
                if (hist != null) return hist;
            } catch (Exception e) {
                LOG.warn("IndustryHistoryStore analytics conceptHistory failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        try {
            for (var r : db.query("SELECT code, effective_date, concept_tags FROM " + TABLE
                    + " WHERE market = :m AND concept_tags IS NOT NULL"
                    + " ORDER BY code, effective_date", market.name()).list(Row.class)) {
                String code = r.asString("code");
                LocalDate d = r.asLocalDate("effective_date");
                if (code == null || d == null) continue;
                out.computeIfAbsent(code, k -> new ArrayList<>())
                    .add(new ConceptVersion(d,
                        StockEnrichmentStore.parseTags(r.asString("concept_tags"))));
            }
        } catch (Exception e) {
            LOG.warn("IndustryHistoryStore.conceptHistory failed: {}", e.getMessage());
        }
        return out;
    }

    /** 分类历史指纹材料（确定性排序，供 taxonomyFingerprint 使用）。 */
    public String fingerprintMaterial(Market market) {
        if (analytics != null) {
            try {
                var fp = analytics.industryFingerprintMaterial(market);
                if (fp != null) return fp;
            } catch (Exception e) {
                LOG.warn("IndustryHistoryStore analytics fingerprintMaterial failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        var sb = new StringBuilder();
        try {
            for (var r : db.query("SELECT code, effective_date, industry, concept_tags FROM " + TABLE
                    + " WHERE market = :m ORDER BY code, effective_date",
                market.name()).list(Row.class)) {
                sb.append(r.asString("code")).append('|')
                    .append(r.asString("effective_date")).append('|')
                    .append(r.asString("industry")).append('|')
                    .append(r.asString("concept_tags")).append('\n');
            }
        } catch (Exception e) {
            sb.append("error:").append(e.getMessage());
        }
        return sb.toString();
    }

    /** 导入旧 JSONL 历史（幂等），返回有效记录数。 */
    public int importJsonl(Path path) {
        if (path == null || !Files.isRegularFile(path)) return 0;
        int n = 0;
        try {
            for (String line : Files.readAllLines(path)) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    var o = JsonUtils.parseObject(line);
                    String code = o.getString("code");
                    String industry = o.getString("industry");
                    String raw = o.getString("effectiveFrom");
                    if (raw == null) raw = o.getString("enrichedAt");
                    List<String> tags = null;
                    JsonArray arr = o.getArray("conceptTags");
                    if (arr != null) {
                        tags = new ArrayList<>();
                        for (int i = 0; i < arr.size(); i++) {
                            String t = arr.getString(i);
                            if (t != null) tags.add(t);
                        }
                    }
                    boolean hasIndustry = industry != null && !industry.isBlank();
                    boolean hasTags = tags != null && !tags.isEmpty();
                    if (code == null || raw == null || (!hasIndustry && !hasTags)) continue;
                    LocalDate d;
                    try {
                        d = Instant.parse(raw).atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
                    } catch (Exception e) {
                        d = LocalDate.parse(raw.substring(0, Math.min(10, raw.length())));
                    }
                    // 无标签行保留 null（不覆盖库内已有标签）；有标签行写入标签
                    record(code, industry, hasTags ? tags : null, d);
                    n++;
                } catch (Exception ignored) {
                    // 单行损坏不影响其它历史
                }
            }
        } catch (Exception e) {
            LOG.warn("IndustryHistoryStore import failed {}: {}", path, e.getMessage());
        }
        return n;
    }

    /** 可回放范围：最早/最晚生效日与记录数。 */
    public Map<String, Object> coverage() {
        if (analytics != null) {
            try {
                var cov = analytics.industryCoverage();
                if (cov != null) return cov;
            } catch (Exception e) {
                LOG.warn("IndustryHistoryStore analytics coverage failed, fallback sqlite: {}",
                    e.getMessage());
            }
        }
        var out = new LinkedHashMap<String, Object>();
        try {
            var r = db.query("SELECT MIN(effective_date) a, MAX(effective_date) b,"
                    + " COUNT(*) n, COUNT(DISTINCT code) codes FROM " + TABLE
                    + " WHERE market = :m", Market.CN.name()).one(Row.class);
            if (r.isPresent()) {
                out.put("replayFrom", r.get().asString("a"));
                out.put("replayTo", r.get().asString("b"));
                out.put("records", r.get().asLong("n"));
                out.put("codes", r.get().asLong("codes"));
            }
        } catch (Exception e) {
            out.put("error", e.getMessage());
        }
        return out;
    }
}
