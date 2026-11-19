package com.jujin.harness.kernel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * appDataDir 启动自检 — 决策链「按顺序命中即停」：
 * 显式覆盖 > 部署态安装目录有库 > 部署态用户池有库 > 首启（安装目录可写优先，否则用户池）
 * > 开发态固定池。选中即校验可写，不可写直接失败（不回落）。
 */
class DataLayoutTest {

    @TempDir
    Path dataRoot;

    private Path releaseJar;

    @BeforeEach
    void sandbox() {
        System.setProperty("harness.data.dir", dataRoot.toString());
        releaseJar = dataRoot.resolve("install/bin/free-harness.jar");
    }

    @AfterEach
    void clear() {
        System.clearProperty("harness.data.dir");
        System.clearProperty("harness.app.dir");
    }

    private Path installData() {
        return dataRoot.resolve("install/data");
    }

    private Path userPool() {
        return dataRoot.resolve("data");
    }

    private Path writeDb(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path db = dir.resolve("market.db");
        Files.writeString(db, "sqlite");
        return db;
    }

    // ── 1. 显式覆盖 ──

    @Test
    void overrideWinsOverEverything() throws Exception {
        Files.createDirectories(installData());
        Files.writeString(installData().resolve("market.db"), "sqlite");
        Path custom = dataRoot.resolve("custom-app-dir");
        Files.createDirectories(custom);
        System.setProperty("harness.app.dir", custom.toString());

        var layout = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(custom, layout.dir());
        assertEquals(DataLayout.SOURCE_OVERRIDE, layout.source());
    }

    @Test
    void overrideNotWritableFailsInsteadOfFallingBack() throws Exception {
        assumeNotRoot();
        Path locked = dataRoot.resolve("locked-app-dir");
        Files.createDirectories(locked);
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            System.setProperty("harness.app.dir", locked.toString());
            var e = assertThrows(IllegalStateException.class,
                () -> DataLayout.resolveAppDataDir(releaseJar));
            assertTrue(e.getMessage().contains(locked.toString()), "错误信息必须含路径");
            assertTrue(e.getMessage().contains("chown"), "错误信息必须给 chown 出路");
            assertTrue(e.getMessage().contains("HARNESS_APP_DIR"), "错误信息必须给 HARNESS_APP_DIR 出路");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    // ── 2/3. 部署态「有库的一方赢」 ──

    @Test
    void deployPrefersOwnInstallData() throws Exception {
        writeDb(installData());
        writeDb(userPool());
        var layout = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(installData(), layout.dir());
        assertEquals(DataLayout.SOURCE_INSTALL, layout.source());
    }

    @Test
    void deployJoinsExistingHomePoolWhenInstallHasNoDb() throws Exception {
        // dev 已在用户池建好 1.9GB → release 加入，不重采
        writeDb(userPool());
        var layout = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(userPool(), layout.dir());
        assertEquals(DataLayout.SOURCE_HOME_POOL, layout.source());
    }

    @Test
    void deployIgnoresEmptyDirectoryWithoutMarketDb() throws Exception {
        // 目录存在不算「有库」：安装目录空目录 → 落到有库的用户池
        Files.createDirectories(installData());
        writeDb(userPool());
        assertEquals(userPool(), DataLayout.resolveAppDataDir(releaseJar).dir());
    }

    // ── 4. 首启：两处都没库 ──

    @Test
    void freshDeployDefaultsToInstallData() {
        var layout = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(installData(), layout.dir());
        assertEquals(DataLayout.SOURCE_FIRST_RUN_INSTALL, layout.source());
    }

    @Test
    void freshDeployFallsBackToHomePoolWhenInstallNotWritable() throws Exception {
        assumeNotRoot();
        Files.createDirectories(installData());
        Files.setPosixFilePermissions(installData(), PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            var layout = DataLayout.resolveAppDataDir(releaseJar);
            assertEquals(userPool(), layout.dir(), "安装目录不可写 → 首启落用户池");
            assertEquals(DataLayout.SOURCE_FIRST_RUN_HOME, layout.source());
        } finally {
            Files.setPosixFilePermissions(installData(), PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void freshDeployFailsWhenNothingIsWritable() throws Exception {
        assumeNotRoot();
        Files.createDirectories(installData());
        Files.setPosixFilePermissions(installData(), PosixFilePermissions.fromString("r-xr-xr-x"));
        Files.createDirectories(dataRoot);
        Files.setPosixFilePermissions(dataRoot, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            var e = assertThrows(IllegalStateException.class,
                () -> DataLayout.resolveAppDataDir(releaseJar));
            assertTrue(e.getMessage().contains("不可写"));
            assertTrue(e.getMessage().contains("chown"));
            assertTrue(e.getMessage().contains("HARNESS_APP_DIR"));
        } finally {
            Files.setPosixFilePermissions(dataRoot, PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(installData(), PosixFilePermissions.fromString("rwx------"));
        }
    }

    // ── 5. 开发态 ──

    @Test
    void devAlwaysUsesUserPool() {
        var devJar = Path.of("/home/dzb/Projects/free-harness/free-harness-app/target/free-harness.jar");
        var layout = DataLayout.resolveAppDataDir(devJar);
        assertEquals(userPool(), layout.dir(),
            "构建目录会被 mvn clean 清空 — 数据永不落入 target/");
        assertEquals(DataLayout.SOURCE_HOME_POOL, layout.source());
    }

    @Test
    void classesRunUsesUserPool() {
        // IDE / mvn exec：无 JAR → 用户级固定池
        assertEquals(userPool(), DataLayout.resolveAppDataDir(null).dir());
    }

    @Test
    void devIgnoresInstallDbBesideRepo() throws Exception {
        // 开发态即使旁边有 data/ 也不认——只认用户池
        writeDb(dataRoot.resolve("install/data"));
        var devJar = Path.of("/home/dzb/Projects/free-harness/free-harness-app/target/free-harness.jar");
        assertEquals(userPool(), DataLayout.resolveAppDataDir(devJar).dir());
    }

    // ── P3-A：安装目录推导 ──

    @Test
    void installDirIsSiblingOfBin() {
        assertEquals(Path.of("/opt/free-harness/data"),
            DataLayout.installDataDir(Path.of("/opt/free-harness/bin/free-harness.jar")));
        assertEquals(Path.of("/tmp/x/dist/data"),
            DataLayout.installDataDir(Path.of("/tmp/x/dist/bin/free-harness.jar")));
    }

    @Test
    void installDirFallsBackToJarParentWhenNotInBin() {
        // jar 直接在安装根 → jar 所在目录
        assertEquals(Path.of("/opt/free-harness/data"),
            DataLayout.installDataDir(Path.of("/opt/free-harness/free-harness.jar")));
        assertNull(DataLayout.installDataDir(null));
    }

    // ── 可写探针 ──

    @Test
    void probeWritableCreatesAndCleansUp() {
        Path fresh = dataRoot.resolve("not-yet/exists");
        assertEquals(DataLayout.WriteResult.OK, DataLayout.probeWritable(fresh));
        assertTrue(Files.isDirectory(fresh));
        try (var entries = Files.list(fresh)) {
            assertEquals(0, entries.count(), "探针文件必须清掉");
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test
    void probeWritableReportsNotWritable() throws Exception {
        assumeNotRoot();
        Path locked = dataRoot.resolve("locked");
        Files.createDirectories(locked);
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertEquals(DataLayout.WriteResult.NOT_WRITABLE, DataLayout.probeWritable(locked));
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void probeWritableNullIsIoError() {
        assertEquals(DataLayout.WriteResult.IO_ERROR, DataLayout.probeWritable(null));
    }

    @Test
    void buildDirSentinelSemantics() {
        assertTrue(DataLayout.isBuildDir(Path.of("/tmp/target/x.jar")));
        assertFalse(DataLayout.isBuildDir(Path.of("/opt/free-harness/bin/free-harness.jar")));
    }

    /** root 下 chmod 挡不住写入（root 无视权限位），涉及 555 的用例直接跳过。 */
    private static void assumeNotRoot() {
        Assumptions.assumeFalse(Set.of("root", "0").contains(System.getProperty("user.name")),
            "root 下权限位不生效，跳过不可写用例");
    }
}
