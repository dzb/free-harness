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
