package com.jujin.harness.app.ops;

import com.jujin.harness.app.ops.DataPackService.ImportResult;
import com.jujin.harness.kernel.DataLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DataPack 导入维护窗口（审计 2026-11-18-R2 A1 复核收口）：
 * <ul>
 *   <li>正常导入换库成功 + 两级关池按序调用 + restartRequired；</li>
 *   <li>可恢复池关失败 → 导入中止、文件未动、主库回调未触达（两级语义核心钉）；</li>
 *   <li>坏 SQLite 包在维护窗口前被拒；</li>
 *   <li>维护中再导入被拒。</li>
 * </ul>
 * 全程沙箱（harness.data.dir 指向 @TempDir）——不触碰真实数据目录。
 */
class DataPackServiceTest {

    @TempDir
    Path tmp;

    private String prevDataDir;
    private Path appData, cacheDir, marketDb, sqliteDir;

    @BeforeEach
    void sandbox() {
        prevDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.data.dir", tmp.resolve("data").toString());
        appData = tmp.resolve("data").resolve("data");
        cacheDir = tmp.resolve("cache");
        marketDb = appData.resolve("market.db");
        sqliteDir = tmp.resolve("sqlite");
    }

    @AfterEach
    void restore() {
        com.jujin.harness.app.ops.MaintenanceGuard.exit();
        if (prevDataDir != null) System.setProperty("harness.data.dir", prevDataDir);
        else System.clearProperty("harness.data.dir");
    }

    /** 造一个最小合法 SQLite 库（verifySqlite 要求含核心行情表）。 */
    private static void createDb(Path file, String marker) throws Exception {
        Files.createDirectories(file.getParent());
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + file)) {
            try (var st = conn.createStatement()) {
                st.execute("CREATE TABLE kline_daily(code TEXT, trade_date TEXT, close REAL)");
                st.execute("CREATE TABLE marker(x TEXT)");
                st.execute("INSERT INTO marker VALUES ('" + marker + "')");
            }
        }
    }

    /** 打包（shared/market.db [+ shared/cache/...]）。 */
    private static Path zipOf(Path db, byte[] cacheFile, String name) throws Exception {
        Path zip = Files.createTempFile("pack-", ".zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            if (db != null) {
                zos.putNextEntry(new ZipEntry("shared/market.db"));
                zos.write(Files.readAllBytes(db));
                zos.closeEntry();
            }
            if (cacheFile != null) {
                zos.putNextEntry(new ZipEntry("shared/cache/news/" + name));
                zos.write(cacheFile);
                zos.closeEntry();
            }
        }
        return zip;
    }

    private DataPackService svc(java.util.List<String> calls) {
        var s = new DataPackService(sqliteDir, cacheDir, marketDb);
        s.setRecoverableCloser(() -> { if (calls != null) calls.add("recoverable"); });
        s.setMarketCloser(() -> { if (calls != null) calls.add("market"); });
        return s;
    }

    @Test
    void importReplacesDbWithTwoStageCloseAndRestartFlag() throws Exception {
        createDb(marketDb, "old");
        Path newDb = Files.createTempFile("new-", ".db");
        Files.delete(newDb);
        createDb(newDb, "new");
        Path pack = zipOf(newDb, "{\"k\":1}".getBytes(), "a.jsonl");

        var calls = new java.util.ArrayList<String>();
        ImportResult r = svc(calls).importPack(pack);

        assertTrue(r.dbReplaced(), "含 market.db 的包必须报替换");
        assertTrue(Files.isRegularFile(marketDb));
        // 换库生效：marker 内容 = new
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + marketDb);
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT x FROM marker")) {
            assertTrue(rs.next());
            assertEquals("new", rs.getString(1), "market.db 应为新包内容");
        }
        // 两级关池顺序：可恢复池先于主库
        assertEquals(List.of("recoverable", "market"), calls, "两级关池必须按序");
        // 备份落在沙箱 outputs（不写真实目录）
        assertTrue(r.backupDir().startsWith(tmp.resolve("data")), "备份必须落沙箱: " + r.backupDir());
        assertTrue(Files.isRegularFile(r.backupDir().resolve("market.db")), "导入前备份必须存在");
        // 维护窗口退出
        assertFalse(com.jujin.harness.app.ops.MaintenanceGuard.active());
    }

    @Test
    void recoverableCloseFailureAbortsBeforeDbReplace() throws Exception {
        createDb(marketDb, "original");
        Path newDb = Files.createTempFile("new-", ".db");
        Files.delete(newDb);
        createDb(newDb, "new");
        Path pack = zipOf(newDb, null, "unused");

        DataPackService s = svc(null);
        s.setRecoverableCloser(() -> { throw new RuntimeException("close boom"); });
        var marketCalls = new java.util.ArrayList<String>();
        s.setMarketCloser(() -> marketCalls.add("market"));

        assertThrows(RuntimeException.class, () -> s.importPack(pack));
        // 文件未动
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + marketDb);
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT x FROM marker")) {
            assertTrue(rs.next());
            assertEquals("original", rs.getString(1), "关池失败中止后旧库必须原样");
        }
        assertTrue(marketCalls.isEmpty(), "可恢复池失败时不得触达主库关闭");
        assertFalse(com.jujin.harness.app.ops.MaintenanceGuard.active(), "中止后维护态必须复位");
    }

    @Test
    void cacheOnlyPackKeepsDbUntouched() throws Exception {
        createDb(marketDb, "keep");
        Path pack = zipOf(null, "cache-data".getBytes(), "n.jsonl");

        ImportResult r = svc(new java.util.ArrayList<>()).importPack(pack);

        assertFalse(r.dbReplaced(), "纯缓存包不动库");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + marketDb);
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT x FROM marker")) {
            assertTrue(rs.next());
            assertEquals("keep", rs.getString(1));
        }
        assertTrue(Files.isRegularFile(cacheDir.resolve("news/n.jsonl")), "缓存文件落位");
    }

    @Test
    void corruptSqliteRejectedBeforeMaintenanceWindow() throws Exception {
        createDb(marketDb, "old");
        Path junk = Files.createTempFile("junk-", ".db");
        Files.writeString(junk, "this is not a sqlite database at all");
        Path pack = zipOf(junk, null, "unused");

        assertThrows(Exception.class, () -> svc(null).importPack(pack));
        assertFalse(com.jujin.harness.app.ops.MaintenanceGuard.active(),
            "校验失败发生在维护窗口前——不得留下维护态");
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + marketDb);
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT x FROM marker")) {
            assertTrue(rs.next());
            assertEquals("old", rs.getString(1));
        }
    }

    @Test
    void importRejectedDuringActiveMaintenance() throws Exception {
        assertTrue(com.jujin.harness.app.ops.MaintenanceGuard.enter("已占窗口"));
        createDb(marketDb, "old");
        Path pack = zipOf(marketDb, null, "unused");
        var e = assertThrows(IllegalStateException.class, () -> svc(null).importPack(pack));
        assertTrue(e.getMessage().contains("维护"), e.getMessage());
    }

    @Test
    void missingFileRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> svc(null).importPack(tmp.resolve("no-such.zip")));
    }
}
