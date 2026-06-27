package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;

import javax.sql.DataSource;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

/**
 * Persists diagnosis results to H2 database for historical review.
 * Schema: diagnosis_history(id, code, market, date, decision, confidence,
 *   position, reasoning, investment_plan, trading_plan, risk_debate,
 *   debate_summary, reports_json, created_at)
 */
public final class DiagnosisRepository {

    private final DataSource ds;

    public DiagnosisRepository(DataSource ds) {
        this.ds = ds;
        ensureSchema();
    }

    private void ensureSchema() {
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("""
                CREATE TABLE IF NOT EXISTS diagnosis_history (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    code VARCHAR(10) NOT NULL,
                    market VARCHAR(2) NOT NULL DEFAULT 'CN',
                    diagnosis_date DATE NOT NULL,
                    decision VARCHAR(20) NOT NULL,
                    confidence INT DEFAULT 0,
                    position INT DEFAULT 0,
                    reasoning TEXT,
                    investment_plan TEXT,
                    trading_plan TEXT,
                    risk_debate TEXT,
                    debate_summary TEXT,
                    reports_json TEXT,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )""");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create diagnosis_history table", e);
        }
    }

    /** Store a diagnosis result. */
    public long save(DiagnosisResult r, Market market) {
        String sql = """
            INSERT INTO diagnosis_history
            (code, market, diagnosis_date, decision, confidence, position,
             reasoning, investment_plan, trading_plan, risk_debate, debate_summary, reports_json)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""";
        try (var c = ds.getConnection(); var ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, r.ticker()); ps.setString(2, market.name());
            ps.setDate(3, java.sql.Date.valueOf(LocalDate.now()));
            ps.setString(4, r.decision().name()); ps.setInt(5, r.confidence() != null ? r.confidence().intValue() : 0);
            ps.setInt(6, r.position() != null ? r.position().intValue() : 0);
            ps.setString(7, trunc(r.reasoning(), 2000));
            ps.setString(8, trunc(r.investmentPlan(), 2000));
            ps.setString(9, trunc(r.tradingPlan(), 2000));
            ps.setString(10, trunc(r.riskDebateSummary(), 2000));
            ps.setString(11, trunc(r.debateSummary(), 3000));
            ps.setString(12, reportsToJson(r));
            ps.executeUpdate();
            var keys = ps.getGeneratedKeys();
            return keys.next() ? keys.getLong(1) : -1;
        } catch (SQLException e) { return -1; }
    }

    /** Query recent diagnoses for a stock (most recent first). */
    public List<Map<String, Object>> query(String code, int limit) {
        String sql = "SELECT * FROM diagnosis_history WHERE code=? ORDER BY diagnosis_date DESC LIMIT ?";
        List<Map<String, Object>> results = new ArrayList<>();
        try (var c = ds.getConnection(); var ps = c.prepareStatement(sql)) {
            ps.setString(1, code); ps.setInt(2, limit);
            var rs = ps.executeQuery();
            while (rs.next()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("date", rs.getDate("diagnosis_date").toString());
                m.put("decision", rs.getString("decision"));
                m.put("confidence", rs.getInt("confidence"));
                m.put("position", rs.getInt("position"));
                m.put("reasoning", rs.getString("reasoning"));
                results.add(m);
            }
        } catch (SQLException ignored) {}
        return results;
    }

    /** Query all diagnoses for a date range. */
    public List<Map<String, Object>> queryRange(LocalDate from, LocalDate to, int limit) {
        String sql = "SELECT * FROM diagnosis_history WHERE diagnosis_date BETWEEN ? AND ? ORDER BY diagnosis_date DESC LIMIT ?";
        List<Map<String, Object>> results = new ArrayList<>();
        try (var c = ds.getConnection(); var ps = c.prepareStatement(sql)) {
            ps.setDate(1, java.sql.Date.valueOf(from));
            ps.setDate(2, java.sql.Date.valueOf(to));
            ps.setInt(3, limit);
            var rs = ps.executeQuery();
            while (rs.next()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("code", rs.getString("code"));
                m.put("date", rs.getDate("diagnosis_date").toString());
                m.put("decision", rs.getString("decision"));
                m.put("confidence", rs.getInt("confidence"));
                m.put("position", rs.getInt("position"));
                results.add(m);
            }
        } catch (SQLException ignored) {}
        return results;
    }

    private static String trunc(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) : s;
    }

    private static String reportsToJson(DiagnosisResult r) {
        var list = new ArrayList<Map<String, String>>();
        for (var a : r.analystReports())
            list.add(Map.of("role", a.role(), "summary",
                a.summary() != null && a.summary().length() > 200
                    ? a.summary().substring(0, 200) : a.summary(), "sentiment", a.sentiment()));
        return JsonUtils.stringify(list);
    }
}
