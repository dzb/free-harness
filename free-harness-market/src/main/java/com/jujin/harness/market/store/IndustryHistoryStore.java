package com.jujin.harness.market.store;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.db.DbWriteGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 行业分类历史 — 按生效日持久化，供回测/研究按 asOf 回放。
 *
 * <p>旧实现只把变化追加到 {@code stock_info_history.jsonl}；本表是该文件的结构化
 * 落库版本，支持 SQL 按日期查询和缺失覆盖统计。历史只能从首次记录开始，无法
 * 凭空还原更早的行业归属；调用方可据 {@link #coverage()} 判断回放起点。
 */
public final class IndustryHistoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(IndustryHistoryStore.class);

    private static final String TABLE = "stock_industry_history";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "    market         CHAR(2)     NOT NULL,\n"
        + "    code           CHAR(6)     NOT NULL,\n"
        + "    industry       VARCHAR(64) NOT NULL,\n"
        + "    effective_date DATE        NOT NULL,\n"
        + "    source         VARCHAR(32) NOT NULL DEFAULT 'stock_info',\n"
        + "    created_at     TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,\n"
        + "    PRIMARY KEY (market, code, effective_date)\n"
        + ")";

    private final Database db;

    @com.jujin.freeway.ioc.annotation.Inject
    public IndustryHistoryStore(Database db) {
        this.db = db;
        db.execute(DDL);
    }

    public void record(String code, String industry, LocalDate effectiveFrom) {
        record(Market.CN, code, industry, effectiveFrom);
    }

    public void record(Market market, String code, String industry, LocalDate effectiveFrom) {
        if (code == null || industry == null || industry.isBlank() || effectiveFrom == null) return;
        DbWriteGate.LOCK.lock();
        try {
            db.execute("INSERT OR REPLACE INTO " + TABLE
                    + " (market, code, industry, effective_date, source)"
                    + " VALUES (:m, :c, :i, :d, 'stock_info')",
                market.name(), code, industry, effectiveFrom.toString());
        } catch (Exception e) {
            LOG.debug("IndustryHistoryStore write failed for {}@{}: {}", code, effectiveFrom, e.getMessage());
        } finally {
            DbWriteGate.LOCK.unlock();
        }
    }

    /** 返回当日生效的行业；没有记录返回 null。 */
    public String industryAt(String code, LocalDate asOf) {
        if (code == null || asOf == null) return null;
        try {
            var row = db.query("SELECT industry FROM " + TABLE
                    + " WHERE market = :m AND code = :c AND effective_date <= :d"
                    + " ORDER BY effective_date DESC LIMIT 1",
                Market.CN.name(), code, asOf.toString()).one(Row.class);
            return row.map(r -> r.asString("industry")).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 某日全市场行业快照（每只股票取不晚于该日的最近一条）。 */
    public Map<String, String> snapshotAt(LocalDate asOf) {
        var out = new LinkedHashMap<String, String>();
        if (asOf == null) return out;
        try {
            var rows = db.query("""
                SELECT h.code, h.industry FROM stock_industry_history h
                JOIN (SELECT code, MAX(effective_date) AS d FROM stock_industry_history
                      WHERE market = :m AND effective_date <= :day GROUP BY code) x
                  ON x.code = h.code AND x.d = h.effective_date
                WHERE h.market = :m""", Market.CN.name(), asOf.toString()).list(Row.class);
            for (var r : rows) out.put(r.asString("code"), r.asString("industry"));
        } catch (Exception e) {
            LOG.debug("IndustryHistoryStore snapshot failed: {}", e.getMessage());
        }
        return out;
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
                    if (code == null || industry == null || raw == null) continue;
                    LocalDate d;
                    try {
                        d = Instant.parse(raw).atZone(ZoneId.systemDefault()).toLocalDate();
                    } catch (Exception e) {
                        d = LocalDate.parse(raw.substring(0, Math.min(10, raw.length())));
                    }
                    record(code, industry, d);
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
