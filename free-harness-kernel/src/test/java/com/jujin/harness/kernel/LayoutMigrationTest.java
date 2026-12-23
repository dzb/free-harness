package com.jujin.harness.kernel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 布局一次性收编（{@link LayoutMigration}）：
 * ① 旧 HARNESS_DATA_DIR 语义（旧用户根）→ HOME + DATA_DIR 拆分；
 * ② 旧 XDG 布局 → HOME（仅 HOME 为空时）；
 * ③ 旧 HOME 数据池 &lt;HOME&gt;/data → DATA_DIR。
 * 所有搬运都不覆盖已存在目标。
 */
class LayoutMigrationTest {

    @TempDir
    Path tmp;

    private static Path write(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    // ═══════ ① 旧 HARNESS_DATA_DIR 语义（旧用户根）拆分 ═══════

    @Test
    void splitLegacyUserRootMovesDataUpAndUserEntriesToHome() throws Exception {
        Path root = tmp.resolve("FH-DATA");
        Path home = tmp.resolve("home/.free-harness");
        write(root.resolve("data/market.db"), "m");
        write(root.resolve("data/experiments.db"), "e");
        write(root.resolve("data/cache/x.jsonl"), "c");
        write(root.resolve("data/analytics/v1/manifest.json"), "{}");
        write(root.resolve("accounts/default.db"), "a");
        write(root.resolve("sessions/s1.json"), "s");
        write(root.resolve("config.json"), "{}");
        write(root.resolve("runtime/boot.json"), "{}");
        write(root.resolve("tui_history"), "h");

        assertTrue(LayoutMigration.splitLegacyDataRoot(root, home));

        // 行情数据上移一层，成为 DATA_DIR 本体
        assertEquals("m", Files.readString(root.resolve("market.db")));
        assertEquals("e", Files.readString(root.resolve("experiments.db")));
        assertEquals("c", Files.readString(root.resolve("cache/x.jsonl")));
        assertEquals("{}", Files.readString(root.resolve("analytics/v1/manifest.json")));
        assertFalse(Files.exists(root.resolve("data")), "空 data/ 目录应删除");
        // 用户级项搬到 HOME
        assertEquals("a", Files.readString(home.resolve("accounts/default.db")));
        assertEquals("s", Files.readString(home.resolve("sessions/s1.json")));
        assertEquals("{}", Files.readString(home.resolve("config.json")));
        assertEquals("{}", Files.readString(home.resolve("runtime/boot.json")));
        assertEquals("h", Files.readString(home.resolve("tui_history")));
        assertFalse(Files.exists(root.resolve("accounts")));
        assertFalse(Files.exists(root.resolve("config.json")));
        // 幂等：再次调用不再动
        assertFalse(LayoutMigration.splitLegacyDataRoot(root, home));
    }

    @Test
    void splitLeavesNewShapeDataDirAlone() throws Exception {
        Path root = tmp.resolve("new-data");
        Path home = tmp.resolve("home2/.free-harness");
        write(root.resolve("market.db"), "m");
        write(root.resolve("cache/x.jsonl"), "c");
        assertFalse(LayoutMigration.splitLegacyDataRoot(root, home));
        assertEquals("m", Files.readString(root.resolve("market.db")));
        assertFalse(Files.exists(home), "新语义不动 HOME");
    }

    @Test
    void splitIgnoresEmptyOrMissingDir() throws Exception {
        Path empty = Files.createDirectories(tmp.resolve("empty-dir"));
        assertFalse(LayoutMigration.splitLegacyDataRoot(empty, tmp.resolve("h/.free-harness")));
        assertFalse(LayoutMigration.splitLegacyDataRoot(tmp.resolve("missing"), tmp.resolve("h/.free-harness")));
    }

    @Test
    void splitDoesNotOverwriteExistingHomeEntries() throws Exception {
        Path root = tmp.resolve("FH2");
        Path home = tmp.resolve("home3/.free-harness");
        write(root.resolve("data/market.db"), "m");
        write(root.resolve("accounts/default.db"), "from-data-root");
        write(home.resolve("accounts/default.db"), "existing-home");
        write(root.resolve("config.json"), "{}");

        assertTrue(LayoutMigration.splitLegacyDataRoot(root, home));

        assertEquals("existing-home", Files.readString(home.resolve("accounts/default.db")),
            "已存在的 HOME 目标不覆盖");
        assertEquals("from-data-root", Files.readString(root.resolve("accounts/default.db")),
            "冲突的源留在原地，不丢数据");
        assertEquals("{}", Files.readString(home.resolve("config.json")), "不冲突的照常搬");
    }

    @Test
    void splitResumesLeftoversAfterMarketDbAlreadyMoved() throws Exception {
        Path root = tmp.resolve("FH-RESUME");
        Path home = tmp.resolve("home-resume/.free-harness");
        write(root.resolve("market.db"), "already-moved");
        write(root.resolve("accounts/default.db"), "leftover-account");
        write(root.resolve("data/experiments.db"), "leftover-data");

        assertTrue(LayoutMigration.splitLegacyDataRoot(root, home),
            "market.db 已在顶层时仍须继续收编上次残余");
        assertEquals("leftover-account", Files.readString(home.resolve("accounts/default.db")));
        assertEquals("leftover-data", Files.readString(root.resolve("experiments.db")));
        assertFalse(LayoutMigration.splitLegacyDataRoot(root, home), "补齐后应幂等");
    }

    // ═══════ ② 旧 XDG 布局 → HOME ═══════

    @Test
    void xdgMigratesToHomeWhenHomeMissing() throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("userhome"));
        Path xdgData = userHome.resolve(".local/share/free-harness");
        Path xdgConfig = userHome.resolve(".config/free-harness");
        Path xdgState = userHome.resolve(".local/state/free-harness/logs");
        write(xdgData.resolve("accounts/default.db"), "a");
        write(xdgData.resolve("data/market.db"), "m");
        write(xdgData.resolve("sessions/s1.json"), "s");
        write(xdgConfig.resolve("config.toml"), "k=1");
        write(xdgConfig.resolve("config.json"), "{}");
        write(xdgState.resolve("app.log"), "log");
        Path home = userHome.resolve(".free-harness");

        assertTrue(LayoutMigration.migrateXdgToHome(home, userHome.toString(),
            null, null, null));

        assertEquals("a", Files.readString(home.resolve("accounts/default.db")));
        assertEquals("m", Files.readString(home.resolve("data/market.db")));
        assertEquals("k=1", Files.readString(home.resolve("config.toml")));
        assertEquals("log", Files.readString(home.resolve("logs/app.log")));
        assertFalse(Files.exists(xdgData), "旧 XDG 数据根已搬走");
        // 幂等
        assertFalse(LayoutMigration.migrateXdgToHome(home, userHome.toString(),
            null, null, null));
    }

    @Test
    void runSandboxHomeDoesNotTouchRealUserHomeXdg() throws Exception {
        Path fakeUserHome = Files.createDirectories(tmp.resolve("real-user"));
        Path fakeXdg = fakeUserHome.resolve(".local/share/free-harness/data/market.db");
        write(fakeXdg, "REAL-USER-DATA");
        Path sandboxHome = tmp.resolve("sandbox-home");
        Path sandboxData = tmp.resolve("sandbox-data");
        String oldUserHome = System.getProperty("user.home");
        String oldHarnessHome = System.getProperty("harness.home");
        String oldDataDir = System.getProperty("harness.data.dir");
        try {
            System.setProperty("user.home", fakeUserHome.toString());
            System.setProperty("harness.home", sandboxHome.toString());
            System.setProperty("harness.data.dir", sandboxData.toString());
            LayoutMigration.run();
            assertTrue(Files.exists(fakeXdg), "harness.home 沙箱不得搬走真实 user.home 的旧 XDG 数据");
            assertFalse(Files.exists(sandboxHome.resolve("data/market.db")),
                "真实 XDG 数据不得被搬进 @TempDir 沙箱 HOME");
        } finally {
            restore("user.home", oldUserHome);
            restore("harness.home", oldHarnessHome);
            restore("harness.data.dir", oldDataDir);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    @Test
    void xdgSkipsWhenHomeAlreadyHasData() throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("userhome2"));
        Path xdgData = userHome.resolve(".local/share/free-harness");
        write(xdgData.resolve("data/market.db"), "old");
        Path home = userHome.resolve(".free-harness");
        write(home.resolve("config.json"), "{}");

        assertFalse(LayoutMigration.migrateXdgToHome(home, userHome.toString(),
            null, null, null), "HOME 已有数据 → 不迁（老用户/已迁移优先）");
        assertEquals("old", Files.readString(xdgData.resolve("data/market.db")),
            "旧 XDG 原样保留");
        assertFalse(Files.exists(home.resolve("data/market.db")));
    }

    @Test
    void xdgMigratesIntoEmptyHomeDirectory() throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("userhome3"));
        Path xdgData = userHome.resolve(".local/share/free-harness");
        write(xdgData.resolve("accounts/default.db"), "a");
        Path home = Files.createDirectories(userHome.resolve(".free-harness"));

        assertTrue(LayoutMigration.migrateXdgToHome(home, userHome.toString(),
            null, null, null));
        assertEquals("a", Files.readString(home.resolve("accounts/default.db")));
    }

    @Test
    void xdgHonoursExplicitXdgEnvDirs() throws Exception {
        Path userHome = Files.createDirectories(tmp.resolve("userhome4"));
        Path customData = tmp.resolve("custom-xdg-data");
        Path customConfig = tmp.resolve("custom-xdg-config");
        Path customState = tmp.resolve("custom-xdg-state");
        write(customData.resolve("free-harness/accounts/default.db"), "a");
        write(customConfig.resolve("free-harness/config.json"), "{}");
        write(customState.resolve("free-harness/logs/app.log"), "log");
        Path home = userHome.resolve(".free-harness");

        assertTrue(LayoutMigration.migrateXdgToHome(home, userHome.toString(),
            customData.toString(), customConfig.toString(), customState.toString()));
        assertEquals("a", Files.readString(home.resolve("accounts/default.db")));
        assertEquals("{}", Files.readString(home.resolve("config.json")));
        assertEquals("log", Files.readString(home.resolve("logs/app.log")));
    }

    // ═══════ ③ 旧 HOME 数据池 → DATA_DIR ═══════

    @Test
    void adoptHomePoolMovesToDataDir() throws Exception {
        Path home = tmp.resolve("home-adopt/.free-harness");
        Path dataDir = tmp.resolve("repo/data");
        write(home.resolve("data/market.db"), "m");
        write(home.resolve("data/experiments.db"), "e");
        write(home.resolve("data/cache/stock_info.jsonl"), "{}");
        write(home.resolve("accounts/default.db"), "a");

        assertTrue(LayoutMigration.adoptLegacyHomePool(home, dataDir));

        assertEquals("m", Files.readString(dataDir.resolve("market.db")));
        assertEquals("e", Files.readString(dataDir.resolve("experiments.db")));
        assertEquals("{}", Files.readString(dataDir.resolve("cache/stock_info.jsonl")));
        assertFalse(Files.exists(home.resolve("data")), "空旧池目录应删除");
        assertEquals("a", Files.readString(home.resolve("accounts/default.db")),
            "HOME 其他用户级数据不动");
    }

    @Test
    void adoptHomePoolSkipsWhenDataDirAlreadyHasMarketDb() throws Exception {
        Path home = tmp.resolve("home-adopt2/.free-harness");
        Path dataDir = tmp.resolve("data2");
        write(home.resolve("data/market.db"), "old-pool");
        write(dataDir.resolve("market.db"), "current");
        assertFalse(LayoutMigration.adoptLegacyHomePool(home, dataDir));
        assertEquals("current", Files.readString(dataDir.resolve("market.db")));
        assertEquals("old-pool", Files.readString(home.resolve("data/market.db")));
    }

    @Test
    void adoptHomePoolResumesLeftoversAfterMarketDbAlreadyMoved() throws Exception {
        Path home = tmp.resolve("home-resume2/.free-harness");
        Path dataDir = tmp.resolve("data-resume2");
        write(home.resolve("data/experiments.db"), "leftover-experiments");
        write(home.resolve("data/cache/a.jsonl"), "leftover-cache");
        write(dataDir.resolve("market.db"), "current");

        assertTrue(LayoutMigration.adoptLegacyHomePool(home, dataDir),
            "market.db 已搬走后仍要收编旧池残余，不能永久 return false");
        assertEquals("leftover-experiments",
            Files.readString(dataDir.resolve("experiments.db")));
        assertEquals("leftover-cache",
            Files.readString(dataDir.resolve("cache/a.jsonl")));
        assertEquals("current", Files.readString(dataDir.resolve("market.db")));
        assertFalse(Files.exists(home.resolve("data")), "搬完空旧池应删除");
    }

    @Test
    void adoptHomePoolIsNoopWhenPoolIsDataDirOrMissing() throws Exception {
        Path home = tmp.resolve("home-adopt3/.free-harness");
        Path pool = home.resolve("data");
        write(pool.resolve("market.db"), "m");
        assertFalse(LayoutMigration.adoptLegacyHomePool(home, pool), "pool == DATA_DIR 时不动");
        Path home2 = Files.createDirectories(tmp.resolve("home-adopt4/.free-harness"));
        Path other = tmp.resolve("other");
        assertFalse(LayoutMigration.adoptLegacyHomePool(home2, other),
            "旧池没有 market.db 时不动");
        assertFalse(Files.exists(other.resolve("market.db")));
    }

    // ═══════ 搬运工具 ═══════

    @Test
    void moveEntryDoesNotOverwriteExistingTarget() throws Exception {
        Path from = write(tmp.resolve("mv/from.txt"), "src");
        Path to = write(tmp.resolve("mv/to.txt"), "keep");
        assertFalse(LayoutMigration.moveEntry(from, to));
        assertEquals("keep", Files.readString(to));
        assertEquals("src", Files.readString(from));
    }

    @Test
    void moveEntryMovesDirectoryTree() throws Exception {
        Path from = tmp.resolve("mv2/dir");
        Path to = tmp.resolve("moved/dir2");
        write(from.resolve("a/b.txt"), "b");
        assertTrue(LayoutMigration.moveEntry(from, to));
        assertEquals("b", Files.readString(to.resolve("a/b.txt")));
        assertFalse(Files.exists(from));
    }
}
