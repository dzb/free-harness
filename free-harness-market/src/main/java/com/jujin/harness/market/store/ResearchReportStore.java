package com.jujin.harness.market.store;

import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.client.EastmoneyResearchReportClient.Report;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 研报元数据存储 — 只存元数据与 PDF 链接，不存全文。
 *
 * <p>表按 {@code info_code} 去重（同一条研报多次采集覆盖），查询按代码 + 日期倒序；
 * {@code fetched_at} 用于 24h 缓存判定，避免每次工具调用都打东财。
 */
public final class ResearchReportStore {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ResearchReportStore.class);

    private static final String TABLE = "research_reports";

    private static final String DDL =
        "CREATE TABLE IF NOT EXISTS " + TABLE + " (\n"
        + "  info_code     TEXT PRIMARY KEY,\n"
        + "  code          TEXT NOT NULL,\n"
        + "  title         TEXT NOT NULL,\n"
        + "  org           TEXT,\n"
        + "  analysts      TEXT,\n"
        + "  rating        TEXT,\n"
        + "  rating_change TEXT,\n"
        + "  publish_date  TEXT,\n"
        + "  industry      TEXT,\n"
        + "  eps_this      REAL,\n"
        + "  pe_this       REAL,\n"
        + "  eps_next      REAL,\n"
        + "  pe_next       REAL,\n"
        + "  pdf_url       TEXT,\n"
        + "  source        TEXT NOT NULL DEFAULT 'eastmoney-report',\n"
        + "  fetched_at    TEXT NOT NULL\n"
        + ")";
    private static final String INDEX =
        "CREATE INDEX IF NOT EXISTS idx_research_reports_code_date"
            + " ON " + TABLE + "(code, publish_date)";
    private static final String FETCH_TABLE = "research_report_fetch";
    private static final String FETCH_DDL =
        "CREATE TABLE IF NOT EXISTS " + FETCH_TABLE + " (\n"
        + "  code       TEXT PRIMARY KEY,\n"
        + "  fetched_at TEXT NOT NULL\n"
        + ")";

    private final Database db;
    private final DuckDbAnalyticsReader analytics;

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchReportStore(Database db) {
        this.db = db;
        this.analytics = DuckDbAnalyticsReader.fromEnvironment(db);
        db.execute(DDL);
        db.execute(INDEX);
        db.execute(FETCH_DDL);
    }

    public record Item(String infoCode, String code, String title, String org, String analysts,
                      String rating, String ratingChange, LocalDate publishDate, String industry,
                      Double epsThis, Double peThis, Double epsNext, Double peNext, String pdfUrl) {}

    /** 幂等写入（按 info_code 覆盖）。 */
    public int upsertAll(List<Report> reports) {
        if (reports == null || reports.isEmpty()) return 0;
        String now = Instant.now().toString();
        db.transaction(() -> {
            for (var r : reports) {
                db.execute("""
                    INSERT INTO research_reports(info_code, code, title, org, analysts, rating,
                      rating_change, publish_date, industry, eps_this, pe_this, eps_next, pe_next,
                      pdf_url, source, fetched_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(info_code) DO UPDATE SET
                      title=excluded.title, org=excluded.org, analysts=excluded.analysts,
                      rating=excluded.rating, rating_change=excluded.rating_change,
                      publish_date=excluded.publish_date, industry=excluded.industry,
                      eps_this=excluded.eps_this, pe_this=excluded.pe_this,
                      eps_next=excluded.eps_next, pe_next=excluded.pe_next,
                      pdf_url=excluded.pdf_url, source=excluded.source,
                      fetched_at=excluded.fetched_at""",
                    r.infoCode(), r.code(), r.title() != null ? r.title() : "",
                    r.org(), r.analysts(), r.rating(), r.ratingChange(),
                    r.publishDate() != null ? r.publishDate().toString() : null,
                    r.industry(), r.epsThisYear(), r.peThisYear(),
                    r.epsNextYear(), r.peNextYear(), r.pdfUrl(), r.source(), now);
            }
        });
        return reports.size();
    }

    public List<Item> query(String code, LocalDate from, String org, int limit) {
        if (analytics != null) {
            try {
                var pq = analytics.researchReports(code, from, org, limit);
                if (pq != null) return pq;
            } catch (Exception e) {
                LOG.warn("ResearchReportStore analytics query failed ({}), fallback sqlite: {}",
                    code, e.getMessage());
            }
        }
        var sql = new StringBuilder(
            "SELECT * FROM " + TABLE + " WHERE code = ? AND publish_date >= ?");
        var args = new ArrayList<Object>();
        args.add(code);
        args.add(from.toString());
        if (org != null && !org.isBlank()) {
            sql.append(" AND (org LIKE ? OR org = ?)");
            args.add("%" + org.strip() + "%");
            args.add(org.strip());
        }
        sql.append(" ORDER BY publish_date DESC LIMIT ?");
        args.add(Math.max(1, Math.min(100, limit)));
        var out = new ArrayList<Item>();
        for (Row r : db.query(sql.toString(), args.toArray()).list(Row.class)) {
            out.add(new Item(r.asString("info_code"), r.asString("code"), r.asString("title"),
                r.asString("org"), r.asString("analysts"), r.asString("rating"),
                r.asString("rating_change"),
                r.asString("publish_date") != null ? LocalDate.parse(r.asString("publish_date")) : null,
                r.asString("industry"),
                dbl(r, "eps_this"), dbl(r, "pe_this"), dbl(r, "eps_next"), dbl(r, "pe_next"),
                r.asString("pdf_url")));
        }
        return out;
    }

    /** 记录一次抓取（即使结果为空也生效，避免空结果被反复请求）。 */
    public void markFetched(String code) {
        db.execute("""
            INSERT INTO research_report_fetch(code, fetched_at) VALUES(?,?)
            ON CONFLICT(code) DO UPDATE SET fetched_at=excluded.fetched_at""",
            code, Instant.now().toString());
    }

    /** 该代码最近一次抓取时间（24h 缓存判定）。 */
    public Optional<Instant> latestFetched(String code) {
        var rows = db.query("SELECT MAX(fetched_at) AS ts FROM " + FETCH_TABLE
            + " WHERE code = ?", code).list(Row.class);
        if (rows.isEmpty()) return Optional.empty();
        String ts = rows.get(0).asString("ts");
        if (ts == null || ts.isBlank()) return Optional.empty();
        try { return Optional.of(Instant.parse(ts)); } catch (Exception e) { return Optional.empty(); }
    }

    private static Double dbl(Row r, String col) {
        var v = r.asBigDecimal(col);
        return v != null ? v.doubleValue() : null;
    }
}
