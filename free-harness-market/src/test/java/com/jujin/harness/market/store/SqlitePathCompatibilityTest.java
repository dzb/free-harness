package com.jujin.harness.market.store;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.kernel.DataLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQLite URL 的路径兼容性：平台原生分隔符、空格、非 ASCII 目录名都必须能落库。
 * 该用例不依赖 POSIX 权限位，Linux/macOS/Windows 同一套断言。
 */
class SqlitePathCompatibilityTest {

    @Test
    void sqliteUrlHandlesNativeSeparatorsSpacesAndUnicode(@TempDir Path dir) throws Exception {
        Path dataDir = dir.resolve("app data/中文 目录");
        Files.createDirectories(dataDir);
        Path dbFile = dataDir.resolve("market.db");

        String url = DataLayout.sqliteUrl(dbFile);
        try (var db = Database.create(PoolConfig.defaults(url, "sa", ""))) {
            db.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT)");
            db.execute("INSERT INTO t (name) VALUES ('ok')");
        }

        assertTrue(Files.isRegularFile(dbFile), "SQLite 必须在含空格/中文的路径下落库: " + dbFile);
    }
}
