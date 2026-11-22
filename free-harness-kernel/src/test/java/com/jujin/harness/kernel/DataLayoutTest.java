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
    /** 非 POSIX 文件系统（Windows）跳过权限位断言。 */
    private static boolean posixPerms() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    private static void assumeNotRoot() {
        Assumptions.assumeFalse(Set.of("root", "0").contains(System.getProperty("user.name")),
            "root 下权限位不生效，跳过不可写用例");
    }

    // ═══════════════════════════════════════════════════════
    // 易失目录（http.port / app.pid）：HARNESS_RUNTIME_DIR > XDG_RUNTIME_DIR > runtimeDir()
    // ═══════════════════════════════════════════════════════

    @Test
    void ephemeralExplicitOverrideWins() throws Exception {
        Path custom = dataRoot.resolve("custom-runtime");
        var layout = DataLayout.resolveEphemeralDir(null, custom.toString(), dataRoot.resolve("xdg").toString());
        assertEquals(custom, layout.dir(), "显式 HARNESS_RUNTIME_DIR 优先于 XDG");
        assertEquals(DataLayout.SOURCE_EPHEMERAL_OVERRIDE, layout.source());
        assertTrue(Files.isDirectory(custom), "必须真的建出目录");
        if (posixPerms()) {
            assertEquals("rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(custom)), "易失目录 0700");
        }
    }

    @Test
    void ephemeralSyspropOverrideAlsoWorks() throws Exception {
        Path custom = dataRoot.resolve("prop-runtime");
        var layout = DataLayout.resolveEphemeralDir(custom.toString(), null, null);
        assertEquals(custom, layout.dir(), "harness.runtime.dir 与 env 同效");
        assertEquals(DataLayout.SOURCE_EPHEMERAL_OVERRIDE, layout.source());
    }

    @Test
    void ephemeralUsesXdgRuntimeWhenWritable() throws Exception {
        Path xdg = dataRoot.resolve("xdg-runtime");
        Files.createDirectories(xdg);
        var layout = DataLayout.resolveEphemeralDir(null, null, xdg.toString());
        assertEquals(xdg.resolve("free-harness"), layout.dir());
        assertEquals(DataLayout.SOURCE_EPHEMERAL_XDG, layout.source());
        assertTrue(Files.isDirectory(layout.dir()));
        if (posixPerms()) {
            assertEquals("rwx------",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(layout.dir())), "0700");
        }
    }

    @Test
    void ephemeralFallsBackToRuntimeDirWithoutXdg() {
        var layout = DataLayout.resolveEphemeralDir(null, null, null);
        assertEquals(DataLayout.runtimeDir(), layout.dir(), "无 XDG → 与今天完全一致");
        assertEquals(DataLayout.SOURCE_EPHEMERAL_FALLBACK, layout.source());
    }

    @Test
    void ephemeralIgnoresMissingXdgDir() {
        // XDG_RUNTIME_DIR 指向不存在的路径（cron/ssh 常见）→ 不替它创建，直接回落
        Path missing = dataRoot.resolve("no-such-xdg");
        var layout = DataLayout.resolveEphemeralDir(null, null, missing.toString());
        assertEquals(DataLayout.SOURCE_EPHEMERAL_FALLBACK, layout.source());
        assertEquals(DataLayout.runtimeDir(), layout.dir());
        assertFalse(Files.exists(missing), "不得替不存在的 XDG 目录造目录");
    }

    @Test
    void ephemeralExplicitNotWritableFailsInsteadOfFallingBack() throws Exception {
        assumeNotRoot();
        Path locked = dataRoot.resolve("locked-runtime");
        Files.createDirectories(locked);
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            var e = assertThrows(IllegalStateException.class,
                () -> DataLayout.resolveEphemeralDir(null, locked.toString(), null));
            assertTrue(e.getMessage().contains(locked.toString()), "错误信息必须含路径");
            assertTrue(e.getMessage().contains("HARNESS_RUNTIME_DIR"), "错误信息给出路");
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    // ═══════════════════════════════════════════════════════
    // XDG 数据/配置/状态覆盖（默认一律不变）
    // ═══════════════════════════════════════════════════════

    @Test
    void dataRootUnsetXdgKeepsLegacyPath() {
        assertEquals(Path.of("/home/u/.free-harness"),
            DataLayout.resolveDataRoot(null, null, null, "/home/u"), "不设任何变量 → ~/.free-harness");
    }

    @Test
    void dataRootPrefersHarnessOverXdg() {
        assertEquals(Path.of("/custom/data"),
            DataLayout.resolveDataRoot(null, "/custom/data", "/xdg-data", "/home/u"),
            "HARNESS_DATA_DIR 仍高于 XDG_DATA_HOME");
    }

    @Test
    void dataRootUsesXdgDataHomeWhenSet() {
        assertEquals(Path.of("/xdg-data/free-harness"),
            DataLayout.resolveDataRoot(null, null, "/xdg-data", "/home/u"));
    }

    @Test
    void configDirUnsetXdgKeepsLegacyPath() {
        assertEquals(Path.of("/home/u/.free-harness"),
            DataLayout.resolveConfigDir(null, Path.of("/home/u/.free-harness")),
            "不设 XDG_CONFIG_HOME → config 仍在用户数据根");
        assertEquals(Path.of("/home/u/.free-harness/config.json"),
            DataLayout.resolveConfigDir("", Path.of("/home/u/.free-harness")).resolve("config.json"));
    }

    @Test
    void configDirUsesXdgConfigHomeWhenSet() {
        assertEquals(Path.of("/xdg-config/free-harness"),
            DataLayout.resolveConfigDir("/xdg-config", Path.of("/home/u/.free-harness")));
    }

    @Test
    void logsDirUnsetXdgKeepsLegacyPath() {
        assertEquals(Path.of("/home/u/.free-harness/logs"),
            DataLayout.resolveLogsDir(null, Path.of("/home/u/.free-harness")), "不设 → 用户数据根/logs");
    }

    @Test
    void logsDirUsesXdgStateHomeWhenSet() {
        assertEquals(Path.of("/xdg-state/free-harness/logs"),
            DataLayout.resolveLogsDir("/xdg-state", Path.of("/home/u/.free-harness")));
    }

    @Test
    void publicAccessorsFollowSandboxWhenNoXdgEnv() {
        // 沙箱用 -Dharness.data.dir 指定数据根；只要进程没有 XDG_CONFIG_HOME/XDG_STATE_HOME，
        // config/logs 就与旧路径逐字节一致（旧 = <dataRoot>/config.json、<dataRoot>/logs）
        Assumptions.assumeTrue(System.getenv("XDG_CONFIG_HOME") == null, "环境设了 XDG_CONFIG_HOME，跳过");
        Assumptions.assumeTrue(System.getenv("XDG_STATE_HOME") == null, "环境设了 XDG_STATE_HOME，跳过");
        assertEquals(dataRoot.resolve("config.json"), DataLayout.configJson());
        assertEquals(dataRoot.resolve("mcp.json"), DataLayout.mcpJson());
        assertEquals(dataRoot.resolve("logs"), DataLayout.logsDir());
        assertEquals(dataRoot.resolve("runtime"), DataLayout.runtimeDir(), "持久 runtime 不动");
    }
}

