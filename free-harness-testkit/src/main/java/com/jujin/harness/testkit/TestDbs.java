package com.jujin.harness.testkit;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;

import java.nio.file.Path;

/**
 * 测试 SQLite 临时库单源（轮次 2 重复治理：此前 16+ 测试文件逐字复制同一段
 * Database.create(PoolConfig.defaults("jdbc:sqlite:...")))。沙箱 @TempDir 配合：
 * db.close() 由各测试自行管理（@AfterAll）。
 */
public final class TestDbs {

    private TestDbs() {}

    /** dir 下建 test.db（busy_timeout 10s——并发写测试必需）。 */
    public static Database tempSqlite(Path dir) {
        return Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("test.db") + "?busy_timeout=10000", "sa", ""));
    }

    /** 系统临时目录 + 纳秒命名变体（无 @TempDir 的测试用；/tmp 在 Windows 不存在）。 */
    public static Database tempSqlite(String prefix) {
        return Database.create(PoolConfig.defaults(
            tempSqliteUrl(prefix), "sa", ""));
    }

    /** 同上，只给 JDBC URL（测试自己 Database.create 的场景）。 */
    public static String tempSqliteUrl(String prefix) {
        return "jdbc:sqlite:" + Path.of(System.getProperty("java.io.tmpdir"),
            prefix + "-" + System.nanoTime() + ".db") + "?busy_timeout=10000";
    }

    /** WAL 双连接变体（跨连接一致性测试专用，如 KlineAdjustConsistencyTest）。 */
    public static Database sqliteWal(Path dbPath) {
        return Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dbPath + "?journal_mode=WAL&busy_timeout=30000", "sa", ""));
    }
}
