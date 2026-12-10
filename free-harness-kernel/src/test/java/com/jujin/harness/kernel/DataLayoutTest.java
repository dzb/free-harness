package com.jujin.harness.kernel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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

    @Test
    void auditDirLivesUnderUserDataRoot() {
        assertEquals(dataRoot.resolve("audit"), DataLayout.auditDir());
    }

    // ── 单文件迁移：SQLite 主文件 + WAL/SHM 必须一起搬 ──

    @Test
    void migrateFileCarriesSqliteWalAndShm() throws Exception {
        Path from = dataRoot.resolve("legacy/registry.db");
        Path to = dataRoot.resolve("new/registry.db");
        Files.createDirectories(from.getParent());
        Files.writeString(from, "main");
        Files.writeString(from.resolveSibling("registry.db-wal"), "committed-in-wal");
        Files.writeString(from.resolveSibling("registry.db-shm"), "shm");

        assertTrue(DataLayout.migrateFile(from, to));

        assertEquals("main", Files.readString(to));
        assertEquals("committed-in-wal", Files.readString(to.resolveSibling("registry.db-wal")),
            "只搬主文件会丢掉 WAL 中已提交的行");
        assertEquals("shm", Files.readString(to.resolveSibling("registry.db-shm")));
        assertFalse(Files.exists(from), "源主文件应删除");
        assertFalse(Files.exists(from.resolveSibling("registry.db-wal")), "源 WAL 应删除");
    }

    @Test
    void migrateFileWithoutSidecarsStillWorks() throws Exception {
        Path from = dataRoot.resolve("legacy/market.db");
        Path to = dataRoot.resolve("new/market.db");
        Files.createDirectories(from.getParent());
        Files.writeString(from, "main");
        assertTrue(DataLayout.migrateFile(from, to));
        assertEquals("main", Files.readString(to));
        assertFalse(Files.exists(to.resolveSibling("market.db-wal")), "不得凭空造 WAL");
    }

    @Test
    void migrateFileLeavesExistingTargetUntouched() throws Exception {
        Path from = dataRoot.resolve("legacy/market.db");
        Path to = dataRoot.resolve("new/market.db");
        Files.createDirectories(from.getParent());
        Files.createDirectories(to.getParent());
        Files.writeString(from, "old");
        Files.writeString(to, "keep");

        assertFalse(DataLayout.migrateFile(from, to));

        assertEquals("keep", Files.readString(to));
        assertEquals("old", Files.readString(from));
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
        // 跨平台模拟“不可写”：用普通文件占据目录位（createDirectories 必失败），
        // 不依赖 POSIX 权限位，Linux/macOS/Windows 行为一致。
        Path locked = dataRoot.resolve("locked-app-dir");
        Files.createFile(locked);
        System.setProperty("harness.app.dir", locked.toString());
        var e = assertThrows(IllegalStateException.class,
            () -> DataLayout.resolveAppDataDir(releaseJar));
        assertTrue(e.getMessage().contains(locked.toString()), "错误信息必须含路径");
        assertTrue(e.getMessage().contains("chown"), "错误信息必须给 chown 出路");
        assertTrue(e.getMessage().contains("HARNESS_APP_DIR"), "错误信息必须给 HARNESS_APP_DIR 出路");
    }

    // ── 2/3. 部署态「有库的一方赢」 ──

    @Test
    void syspropAppDirWinsOverEnv() throws Exception {
        Path sys = dataRoot.resolve("sys-app");
        Path env = dataRoot.resolve("env-app");
        Files.createDirectories(sys);
        Files.createDirectories(env);
        System.setProperty("harness.app.dir", sys.toString());
        var layout = DataLayout.resolveAppDataDir(releaseJar, env.toString());
        assertEquals(sys, layout.dir(), "sysprop 必须压过 env，与其他配置级联一致");
        assertEquals(DataLayout.SOURCE_OVERRIDE, layout.source());
    }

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
        // 跨平台：安装目录被同名普通文件占据 → probeWritable 非 OK → 回落用户池
        Files.createDirectories(installData().getParent());
        Files.createFile(installData());
        var layout = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(userPool(), layout.dir(), "安装目录不可写 → 首启落用户池");
        assertEquals(DataLayout.SOURCE_FIRST_RUN_HOME, layout.source());
    }

    @Test
    void freshDeployFailsWhenNothingIsWritable() throws Exception {
        // 安装目录与用户池都被普通文件占据 → 两处都不可写 → 启动失败
        Files.createDirectories(installData().getParent());
        Files.createFile(installData());
        Files.createFile(userPool());
        var e = assertThrows(IllegalStateException.class,
            () -> DataLayout.resolveAppDataDir(releaseJar));
        assertTrue(e.getMessage().contains("不可写"));
        assertTrue(e.getMessage().contains("chown"));
        assertTrue(e.getMessage().contains("HARNESS_APP_DIR"));
    }

    // ── 5. 开发态 ──

    @Test
    void devAlwaysUsesUserPool() {
        var devJar = dataRoot.resolve("repo/free-harness-app/target/free-harness.jar");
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
        var devJar = dataRoot.resolve("repo/free-harness-app/target/free-harness.jar");
        assertEquals(userPool(), DataLayout.resolveAppDataDir(devJar).dir());
    }

    // ── P3-A：安装目录推导 ──

    @Test
    void installDirIsSiblingOfBin() {
        Path install = dataRoot.resolve("opt/free-harness");
        assertEquals(install.resolve("data"),
            DataLayout.installDataDir(install.resolve("bin/free-harness.jar")));
        Path dist = dataRoot.resolve("x/dist");
        assertEquals(dist.resolve("data"),
            DataLayout.installDataDir(dist.resolve("bin/free-harness.jar")));
    }

    @Test
    void installDirFallsBackToJarParentWhenNotInBin() {
        // jar 直接在安装根 → jar 所在目录
        Path install = dataRoot.resolve("opt/free-harness");
        assertEquals(install.resolve("data"),
            DataLayout.installDataDir(install.resolve("free-harness.jar")));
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
        // 跨平台只读文件系统：JDK 自带的 jrt:/（Linux/macOS/Windows 都存在）。
        // probeWritable 对 ReadOnlyFileSystemException 显式归 NOT_WRITABLE。
        Path readOnly = java.nio.file.FileSystems.getFileSystem(
            java.net.URI.create("jrt:/")).getPath("/modules/java.base");
        Assumptions.assumeTrue(Files.exists(readOnly), "当前运行时无 jrt 镜像，跳过只读 FS 用例");
        assertEquals(DataLayout.WriteResult.NOT_WRITABLE, DataLayout.probeWritable(readOnly));
    }

    @Test
    void probeWritableNullIsIoError() {
        assertEquals(DataLayout.WriteResult.IO_ERROR, DataLayout.probeWritable(null));
    }

    @Test
    void buildDirSentinelSemantics() {
        assertTrue(DataLayout.isBuildDir(dataRoot.resolve("target/x.jar")));
        assertFalse(DataLayout.isBuildDir(dataRoot.resolve("opt/free-harness/bin/free-harness.jar")));
    }

    /** 0700 / POSIX 权限位断言仅在有 POSIX 属性视图的平台生效（其余平台跳过该断言，用例仍运行）。 */
    private static boolean posixPerms() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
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
        // 跨平台：同名普通文件占据目录位 → requireWritable 必失败
        Path locked = dataRoot.resolve("locked-runtime");
        Files.createFile(locked);
        var e = assertThrows(IllegalStateException.class,
            () -> DataLayout.resolveEphemeralDir(null, locked.toString(), null));
        assertTrue(e.getMessage().contains(locked.toString()), "错误信息必须含路径");
        assertTrue(e.getMessage().contains("HARNESS_RUNTIME_DIR"), "错误信息给出路");
    }

    // ═══════════════════════════════════════════════════════
    // 布局模式：legacy（老用户）vs xdg（新装）—— legacy 检测优先于被动 XDG 变量
    // ═══════════════════════════════════════════════════════

    /** 造一个"老用户" HOME（含 .free-harness 目录）。 */
    private Path legacyHome() throws Exception {
        Path home = dataRoot.resolve("home-legacy");
        Files.createDirectories(home.resolve(".free-harness"));
        return home;
    }

    /** 造一个"新装" HOME（无 .free-harness）。 */
    private Path freshHome() throws Exception {
        Path home = dataRoot.resolve("home-fresh");
        Files.createDirectories(home);
        return home;
    }

    @Test
    void modeIsLegacyWhenOldDirExists() throws Exception {
        Path home = legacyHome();
        assertEquals(DataLayout.LayoutMode.LEGACY,
            DataLayout.resolveLayoutMode(null, null, home.resolve(".free-harness")));
        assertEquals("legacy", DataLayout.resolveLayoutMode(null, null,
            home.resolve(".free-harness")) == DataLayout.LayoutMode.LEGACY ? "legacy" : "xdg");
    }

    @Test
    void modeIsXdgForNewInstall() throws Exception {
        Path home = freshHome();
        assertEquals(DataLayout.LayoutMode.XDG,
            DataLayout.resolveLayoutMode(null, null, home.resolve(".free-harness")));
    }

    @Test
    void explicitDataDirIsTreatedAsLegacyMode() {
        // 用户自己选了路径 → config/logs 跟随数据根（第 1 步行为不变），不投 XDG 默认
        assertEquals(DataLayout.LayoutMode.LEGACY,
            DataLayout.resolveLayoutMode(null, "/custom/data", Path.of("/nope/.free-harness")));
    }

    // ── 老用户：三个目录全落 legacy ─────────────────────────

    @Test
    void legacyUserKeepsAllThreeDirsUnderOldRoot() throws Exception {
        Path home = legacyHome();
        Path legacy = home.resolve(".free-harness");
        var mode = DataLayout.LayoutMode.LEGACY;

        assertEquals(legacy, DataLayout.resolveDataRoot(null, null, null, home.toString()),
            "老用户：数据根不变");
        assertEquals(legacy,
            DataLayout.resolveConfigDir(null, null, null, home.toString(), legacy, mode),
            "老用户：config 仍在 ~/.free-harness（不搬到 ~/.config）");
        assertEquals(legacy.resolve("logs"),
            DataLayout.resolveLogsDir(null, null, null, home.toString(), legacy, mode),
            "老用户：logs 仍在 ~/.free-harness/logs");
    }

    @Test
    void legacyUserIgnoresPassivelySetXdgDataHome() throws Exception {
        Path home = legacyHome();
        // 桌面发行版常导出 XDG_DATA_HOME：老用户不得被它搬走
        assertEquals(home.resolve(".free-harness"),
            DataLayout.resolveDataRoot(null, null, home.resolve("xdg-data").toString(), home.toString()),
            "legacy 检测优先于被动存在的 XDG_DATA_HOME");
    }

    @Test
    void legacyUserDoesNotTouchXdgSpecDirs() throws Exception {
        Path home = legacyHome();
        Path legacy = home.resolve(".free-harness");
        var mode = DataLayout.resolveLayoutMode(null, null, legacy);
        Path data = DataLayout.resolveDataRoot(null, null, null, home.toString());
        Path cfg = DataLayout.resolveConfigDir(null, null, null, home.toString(), data, mode);
        Path logs = DataLayout.resolveLogsDir(null, null, null, home.toString(), data, mode);

        assertFalse(data.startsWith(home.resolve(".local")), "legacy 下不得落 ~/.local/share");
        assertFalse(cfg.startsWith(home.resolve(".config")), "legacy 下不得落 ~/.config");
        assertFalse(logs.startsWith(home.resolve(".local")), "legacy 下不得落 ~/.local/state");
        assertFalse(Files.exists(home.resolve(".local")), "不得创建 ~/.local");
        assertFalse(Files.exists(home.resolve(".config")), "不得创建 ~/.config");
    }

    // ── 新装：XDG 规范默认（未设变量时也用规范默认值）─────

    @Test
    void newInstallWithoutXdgEnvUsesSpecDefaults() throws Exception {
        Path home = freshHome();
        var mode = DataLayout.resolveLayoutMode(null, null, home.resolve(".free-harness"));
        Path data = DataLayout.resolveDataRoot(null, null, null, home.toString());
        assertEquals(DataLayout.LayoutMode.XDG, mode);
        assertEquals(home.resolve(".local/share/free-harness"), data);
        assertEquals(home.resolve(".config/free-harness"),
            DataLayout.resolveConfigDir(null, null, null, home.toString(), data, mode));
        assertEquals(home.resolve(".local/state/free-harness/logs"),
            DataLayout.resolveLogsDir(null, null, null, home.toString(), data, mode));
    }

    @Test
    void newInstallHonoursExplicitXdgVariables() throws Exception {
        Path home = freshHome();
        var mode = DataLayout.LayoutMode.XDG;
        Path xdgData = dataRoot.resolve("xdg-data");
        Path xdgConfig = dataRoot.resolve("xdg-config");
        Path xdgState = dataRoot.resolve("xdg-state");
        assertEquals(xdgData.resolve("free-harness"),
            DataLayout.resolveDataRoot(null, null, xdgData.toString(), home.toString()));
        assertEquals(xdgConfig.resolve("free-harness"),
            DataLayout.resolveConfigDir(null, null, xdgConfig.toString(), home.toString(),
                xdgData.resolve("free-harness"), mode));
        assertEquals(xdgState.resolve("free-harness/logs"),
            DataLayout.resolveLogsDir(null, null, xdgState.toString(), home.toString(),
                xdgData.resolve("free-harness"), mode));
    }

    @Test
    void legacyModeIgnoresPassiveXdgConfigAndState() {
        // 老用户环境里被动导出 XDG_CONFIG_HOME/XDG_STATE_HOME（桌面发行版常见）→ 一律忽略，
        // 否则 config 被引导到 ~/.config/free-harness 而 key 在 ~/.free-harness → "API key 丢了"
        Path home = dataRoot.resolve("home-u");
        Path legacy = home.resolve(".free-harness");
        Path xdgConfig = dataRoot.resolve("xdg-config");
        Path xdgState = dataRoot.resolve("xdg-state");
        assertEquals(legacy,
            DataLayout.resolveConfigDir(null, null, xdgConfig.toString(), home.toString(), legacy,
                DataLayout.LayoutMode.LEGACY));
        assertEquals(legacy.resolve("logs"),
            DataLayout.resolveLogsDir(null, null, xdgState.toString(), home.toString(), legacy,
                DataLayout.LayoutMode.LEGACY));
    }

    @Test
    void explicitHarnessConfigDirWinsInBothModes() {
        Path home = dataRoot.resolve("home-u");
        Path legacy = home.resolve(".free-harness");
        Path explicit = dataRoot.resolve("explicit/conf");
        Path prop = dataRoot.resolve("prop/conf");
        // env 级（HARNESS_CONFIG_DIR）
        assertEquals(explicit,
            DataLayout.resolveConfigDir(null, explicit.toString(),
                dataRoot.resolve("xdg-config").toString(), home.toString(), legacy,
                DataLayout.LayoutMode.LEGACY), "legacy 下显式配置目录仍然生效");
        assertEquals(explicit,
            DataLayout.resolveConfigDir(null, explicit.toString(),
                dataRoot.resolve("xdg-config").toString(), home.toString(), legacy,
                DataLayout.LayoutMode.XDG), "xdg 下同样最高优先");
        // sysprop 级（harness.config.dir）压过 env
        assertEquals(prop,
            DataLayout.resolveConfigDir(prop.toString(), explicit.toString(), null, home.toString(), legacy,
                DataLayout.LayoutMode.LEGACY));
    }

    @Test
    void explicitHarnessLogDirWinsInBothModes() {
        Path home = dataRoot.resolve("home-u");
        Path legacy = home.resolve(".free-harness");
        Path explicit = dataRoot.resolve("explicit/logs");
        Path prop = dataRoot.resolve("prop/logs");
        assertEquals(explicit,
            DataLayout.resolveLogsDir(null, explicit.toString(),
                dataRoot.resolve("xdg-state").toString(), home.toString(), legacy,
                DataLayout.LayoutMode.LEGACY), "legacy 下显式日志目录仍然生效");
        assertEquals(explicit,
            DataLayout.resolveLogsDir(null, explicit.toString(),
                dataRoot.resolve("xdg-state").toString(), home.toString(), legacy,
                DataLayout.LayoutMode.XDG));
        assertEquals(prop,
            DataLayout.resolveLogsDir(prop.toString(), explicit.toString(), null, home.toString(), legacy,
                DataLayout.LayoutMode.LEGACY));
    }

    @Test
    void shadowWarningWhenLegacyConfigMissingButXdgConfigExists() throws Exception {
        Path home = dataRoot.resolve("shadow-home");
        Path xdgCfg = home.resolve(".config/free-harness/config.json");
        Files.createDirectories(xdgCfg.getParent());
        Files.writeString(xdgCfg, "{}");
        Path legacyRoot = home.resolve(".free-harness");
        Files.createDirectories(legacyRoot);

        String msg = DataLayout.shadowWarning(legacyRoot, legacyRoot.resolve("config.json"), xdgCfg);
        assertNotNull(msg, "数据根无 config、XDG 有 → 必须给出提示");
        assertTrue(msg.contains(xdgCfg.toString()), msg);
        assertTrue(msg.contains(legacyRoot.toString()), msg);
        assertTrue(msg.contains("不会自动搬迁"), msg);

        // 数据根本身有 config → 不提示（同一份就在用，不是"丢失"场景）
        Files.writeString(legacyRoot.resolve("config.json"), "{}");
        assertNull(DataLayout.shadowWarning(legacyRoot, legacyRoot.resolve("config.json"), xdgCfg));

        // XDG 那份不存在 → 不提示
        Files.delete(legacyRoot.resolve("config.json"));
        Files.delete(xdgCfg);
        assertNull(DataLayout.shadowWarning(legacyRoot, legacyRoot.resolve("config.json"), xdgCfg));
    }

    @Test
    void xdgConfigFileFollowsSpecDefault() {
        Path home = dataRoot.resolve("home-u");
        Path xdgConfig = dataRoot.resolve("xdg-config");
        assertEquals(home.resolve(".config/free-harness/config.json"),
            DataLayout.xdgConfigFile(null, home.toString()));
        assertEquals(xdgConfig.resolve("free-harness/config.json"),
            DataLayout.xdgConfigFile(xdgConfig.toString(), home.toString()));
    }

    // ── 显式 HARNESS_DATA_DIR 盖过 legacy ───────────────────

    @Test
    void explicitDataDirOverridesLegacyDetection() throws Exception {
        Path home = legacyHome();
        Path customData = dataRoot.resolve("custom/data");
        Path customProp = dataRoot.resolve("custom/prop");
        assertEquals(customData,
            DataLayout.resolveDataRoot(null, customData.toString(), null, home.toString()),
            "HARNESS_DATA_DIR 永远是第一优先级，压过 legacy 检测");
        assertEquals(customProp,
            DataLayout.resolveDataRoot(customProp.toString(), customData.toString(), null, home.toString()),
            "sysprop 仍高于 env");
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

    // ── 布局契约：一种布局，一次断言全部路径 ────────────────
    // 上面各条按 resolver 逐个覆盖；这里按「布局」组合断言——单个 resolver 各自通过、
    // 组合却错位（config 跟了 XDG、data 跟了 legacy）是完全可能的，这三条钉的是组合。
    // 对应 STORAGE.md「XDG 布局与老用户兼容」的解析表。

    @Test
    void contractLegacyLayoutResolvesAllPathsTogether() throws Exception {
        Path home = Files.createDirectories(dataRoot.resolve("home-legacy"));
        Path legacy = Files.createDirectories(home.resolve(".free-harness"));
        Path xdgRuntime = Files.createDirectories(home.resolve("xdg-runtime"));
        // 故意把三个 XDG 变量都"导出"：legacy 下必须一律忽略（除易失目录）
        Path xdgData = home.resolve("xdg-data");
        Path xdgConfig = home.resolve("xdg-config");
        Path xdgState = home.resolve("xdg-state");

        var mode = DataLayout.resolveLayoutMode(null, null, legacy);
        Path data = DataLayout.resolveDataRoot(null, null, xdgData.toString(), home.toString());
        Path cfg = DataLayout.resolveConfigDir(null, null, xdgConfig.toString(), home.toString(), data, mode);
        Path logs = DataLayout.resolveLogsDir(null, null, xdgState.toString(), home.toString(), data, mode);
        var eph = DataLayout.resolveEphemeralDir(null, null, xdgRuntime.toString());

        assertEquals(DataLayout.LayoutMode.LEGACY, mode);
        assertEquals(legacy, data, "被动 XDG_DATA_HOME 不得搬走老用户数据根");
        assertEquals(data, cfg, "legacy：config 跟数据根（否则 = API key 看起来丢了）");
        assertEquals(data.resolve("logs"), logs, "legacy：logs 跟数据根");
        // 易失目录与布局模式无关：有可写 XDG_RUNTIME_DIR 就用 tmpfs
        assertEquals(xdgRuntime.resolve("free-harness"), eph.dir(), "port/pid 走 tmpfs");
        assertEquals(DataLayout.SOURCE_EPHEMERAL_XDG, eph.source());
    }

    @Test
    void contractXdgLayoutResolvesAllPathsTogether() throws Exception {
        Path home = Files.createDirectories(dataRoot.resolve("home-new"));   // 没有 .free-harness
        var mode = DataLayout.resolveLayoutMode(null, null, home.resolve(".free-harness"));
        Path data = DataLayout.resolveDataRoot(null, null, null, home.toString());
        Path cfg = DataLayout.resolveConfigDir(null, null, null, home.toString(), data, mode);
        Path logs = DataLayout.resolveLogsDir(null, null, null, home.toString(), data, mode);
        var eph = DataLayout.resolveEphemeralDir(null, null, null);           // 无 XDG_RUNTIME_DIR

        assertEquals(DataLayout.LayoutMode.XDG, mode);
        assertEquals(home.resolve(".local/share/free-harness"), data, "新装数据根按 XDG 规范默认");
        assertEquals(home.resolve(".config/free-harness"), cfg);
        assertEquals(home.resolve(".local/state/free-harness/logs"), logs);
        assertEquals(DataLayout.runtimeDir(), eph.dir(), "无 XDG_RUNTIME_DIR → 回落数据根/runtime");
        assertEquals(DataLayout.SOURCE_EPHEMERAL_FALLBACK, eph.source());
        assertFalse(Files.exists(home.resolve(".free-harness")), "新装不得凭空造出旧布局目录");
    }

    @Test
    void contractExplicitOverridesWinInBothLayouts() throws Exception {
        for (boolean legacyExists : new boolean[]{true, false}) {
            Path home = Files.createDirectories(dataRoot.resolve("home-explicit-" + legacyExists));
            Path legacy = home.resolve(".free-harness");
            if (legacyExists) Files.createDirectories(legacy);
            Path customData = home.resolve("custom-data");
            Path customConf = home.resolve("custom-conf");
            Path customLogs = home.resolve("custom-logs");

            var mode = DataLayout.resolveLayoutMode(customData.toString(), null, legacy);
            Path data = DataLayout.resolveDataRoot(customData.toString(), null,
                home.resolve("xdg-data").toString(), home.toString());
            Path cfg = DataLayout.resolveConfigDir(null, customConf.toString(),
                home.resolve("xdg-conf").toString(), home.toString(), data, mode);
            Path logs = DataLayout.resolveLogsDir(null, customLogs.toString(),
                home.resolve("xdg-state").toString(), home.toString(), data, mode);

            assertEquals(customData, data, "HARNESS_DATA_DIR 压过 legacy 检测与 XDG（legacyExists="
                + legacyExists + "）");
            assertEquals(customConf, cfg, "HARNESS_CONFIG_DIR 在两种布局下都最高优先");
            assertEquals(customLogs, logs, "HARNESS_LOG_DIR 在两种布局下都最高优先");
        }
    }
}
