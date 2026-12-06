package com.jujin.harness.market.migration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseSplitMigrationTest {

    @TempDir
    Path dir;

    @Test
    void failedSplitKeepsPreExistingMarketDb() throws Exception {
        Class.forName("org.sqlite.JDBC");

        // 已存在的目标库：迁移前就有一份可用数据
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("market.db"));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE marker(v TEXT)");
            st.execute("INSERT INTO marker VALUES ('keep')");
            st.execute("CREATE TABLE data_coverage(a TEXT, b TEXT)");   // 与旧库列数不一致 → 迁移失败
        }

        // 旧库：data_coverage 只有 1 列，INSERT SELECT 会报列数不匹配
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("harness.db"));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE data_coverage(x TEXT)");
            st.execute("INSERT INTO data_coverage VALUES ('x')");
        }

        assertTrue(DatabaseSplitMigration.needed(dir));
        assertThrows(Exception.class, () -> DatabaseSplitMigration.run(dir));

        assertTrue(Files.exists(dir.resolve("market.db")), "迁移失败不得删除迁移前就存在的目标库");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("market.db"));
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM marker")) {
            assertTrue(rs.next());
            assertEquals("keep", rs.getString(1));
        }
    }
}
