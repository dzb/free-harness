package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** S1：旧版本表（无 revision_id/observed_date）升级后仍可读。 */
class FundamentalsStoreMigrationTest {

    @TempDir
    Path dir;

    @Test
    void latestOnlyReportIsMigratedExactlyOnce() {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("latest-only.db") + "?busy_timeout=10000", "sa", ""));
        try {
            // 旧库快照表 fin_data（收敛前与 fin_data_versions 双写）
            db.execute("""
                CREATE TABLE fin_data (
                    code VARCHAR(6) NOT NULL, report_date DATE NOT NULL, publish_date DATE,
                    revenue DECIMAL(20,4), net_profit DECIMAL(20,4), roe DECIMAL(10,4),
                    eps DECIMAL(12,4), bps DECIMAL(12,4), gross_margin DECIMAL(10,4),
                    net_margin DECIMAL(10,4), debt_ratio DECIMAL(10,4), current_ratio DECIMAL(10,4),
                    revenue_yoy DECIMAL(10,4), profit_yoy DECIMAL(10,4), op_cf_ps DECIMAL(12,4),
                    total_assets DECIMAL(20,4), total_equity DECIMAL(20,4),
                    fetched_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (code, report_date))""");
            db.execute("""
                INSERT INTO fin_data(code, report_date, publish_date, eps)
                VALUES ('600012', '2024-09-30', '2024-10-15', 3)""");

            new FundamentalsStore(db);
            new FundamentalsStore(db);
            var reopened = new FundamentalsStore(db);
            assertEquals("view",
                db.query("SELECT type FROM sqlite_master WHERE name = 'fin_data'")
                    .one(com.jujin.freeway.db.Row.class).get().asString("type"),
                "fin_data 应已收敛为兼容视图");
            assertEquals(1L, reopened.replayCoverage("600012").versions());
            assertEquals(1L, reopened.replayCoverage("600012").legacyRevisions());
            assertTrue(reopened.query("600012", LocalDate.of(2024, 10, 20)).contains("EPS:3"));
            assertTrue(reopened.queryHistoryStrict("600012", LocalDate.of(2024, 10, 14), 90, 1)
                .isEmpty());
            assertEquals(1, reopened.count("600012"));
            assertTrue(reopened.queryRows("600012").get(0).eps()
                .compareTo(new java.math.BigDecimal("3")) == 0);
        } finally {
            db.close();
        }
    }

    @Test
    void legacyVersionTableMigrates() {
        var db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("legacy.db") + "?busy_timeout=10000", "sa", ""));
        try {
            db.execute("""
                CREATE TABLE fin_data_versions (
                    code VARCHAR(6) NOT NULL, report_date DATE NOT NULL,
                    visible_date DATE NOT NULL, publish_date DATE,
                    revenue DECIMAL(20,4), net_profit DECIMAL(20,4), roe DECIMAL(10,4),
                    eps DECIMAL(12,4), bps DECIMAL(12,4), gross_margin DECIMAL(10,4),
                    net_margin DECIMAL(10,4), debt_ratio DECIMAL(10,4), current_ratio DECIMAL(10,4),
                    revenue_yoy DECIMAL(10,4), profit_yoy DECIMAL(10,4), op_cf_ps DECIMAL(12,4),
                    total_assets DECIMAL(20,4), total_equity DECIMAL(20,4),
                    fetched_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (code, report_date, visible_date))""");
            db.execute("INSERT INTO fin_data_versions(code, report_date, visible_date, publish_date,"
                + " net_profit, eps) VALUES('600519','2024-09-30','2024-10-15','2024-10-15',10,1)");

            var store = new FundamentalsStore(db);
            var rows = store.loadAllRows().get("600519");
            assertNotNull(rows);
            assertEquals(1, rows.size());
            assertEquals(LocalDate.of(2024, 10, 15), rows.get(0).visibleDate());
            assertEquals(LocalDate.of(2024, 10, 15), rows.get(0).observedDate());
        } finally {
            db.close();
        }
    }
}
