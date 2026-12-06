package com.jujin.harness.market.migration;

import com.jujin.harness.kernel.DataLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/** S3：真实 SQLite WAL 文件迁移后仍能读到 WAL 中已提交的行。 */
class DataLayoutWalMigrationTest {

    @TempDir
    Path dir;

    @Test
    void migrateFileCopiesCommittedWalRows() throws Exception {
        Class.forName("org.sqlite.JDBC");
        Path live = dir.resolve("live.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + live);
             Statement st = c.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA wal_autocheckpoint=0");
            st.execute("CREATE TABLE t(v TEXT)");
            st.execute("INSERT INTO t VALUES('checkpointed')");
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            st.execute("INSERT INTO t VALUES('in-wal')");
            assertTrue(Files.exists(dir.resolve("live.db-wal")), "WAL 应保留");

            Path from = Files.createDirectories(dir.resolve("legacy")).resolve("registry.db");
            Files.copy(live, from);
            Files.copy(dir.resolve("live.db-wal"), dir.resolve("legacy/registry.db-wal"));
            if (Files.exists(dir.resolve("live.db-shm"))) {
                Files.copy(dir.resolve("live.db-shm"), dir.resolve("legacy/registry.db-shm"));
            }
        }

        Path from = dir.resolve("legacy/registry.db");
        Path to = dir.resolve("new/registry.db");
        assertTrue(DataLayout.migrateFile(from, to));
        assertTrue(Files.exists(to.resolveSibling("registry.db-wal")),
            "目标应保留 WAL 旁文件");

        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + to);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(rs.next());
            assertEquals(2, rs.getInt(1), "迁移必须包含 WAL 中已提交的第二行");
        }
    }
}
