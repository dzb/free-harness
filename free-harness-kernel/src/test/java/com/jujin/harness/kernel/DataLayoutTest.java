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
 * 目录布局（HOME / APP_DIR / DATA_DIR 三段）：
 * <ul>
 *   <li>HOME 固定 {@code ~/.free-harness}（测试用 -Dharness.home 沙箱）；</li>
 *   <li>APP_DIR 探测：部署态 = jar 安装根；开发态 = 仓库主根（worktree → 主仓库根）；</li>
 *   <li>DATA_DIR：-Dharness.data.dir &gt; HARNESS_DATA_DIR &gt; &lt;APP_DIR&gt;/data（目录本体）。</li>
 * </ul>
 */
class DataLayoutTest {

    @TempDir
    Path sandbox;

    private Path home;
    private Path dataDir;

    @BeforeEach
    void sandboxProps() {
        home = sandbox.resolve("home");
        dataDir = sandbox.resolve("data");
        System.setProperty("harness.home", home.toString());
        System.setProperty("harness.data.dir", dataDir.toString());
    }

    @AfterEach
    void clearProps() {
        System.clearProperty("harness.home");
        System.clearProperty("harness.data.dir");
    }

    private Path writeFile(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    // ═══════════════════════ HOME ═══════════════════════

    @Test
    void homeDefaultsToUserHomeDotFreeHarness() {
        Path resolved = DataLayout.resolveHome(null, sandbox.toString());
        assertEquals(sandbox.resolve(".free-harness"), resolved);
        assertEquals(sandbox.resolve(".free-harness"), DataLayout.resolveHome("  ", sandbox.toString()));
    }

    @Test
    void homePropOverrides() {
        Path custom = sandbox.resolve("custom-home");
        assertEquals(custom, DataLayout.resolveHome(custom.toString(), "C:/ignored/userhome"));
    }

    @Test
    void homeIsFixedAndConfigLivesAtHomeRoot() {
        // 设了 harness.home → 所有用户级目录都跟着 HOME 走（无 env 覆盖面）
        assertEquals(home, DataLayout.homeDir());
        assertEquals(home.resolve("audit"), DataLayout.auditDir());
        assertEquals(home.resolve("accounts"), DataLayout.accountsDir());
        assertEquals(home.resolve("sessions"), DataLayout.sessionsDir());
        assertEquals(home.resolve("logs"), DataLayout.logsDir());
        assertEquals(home.resolve("runtime"), DataLayout.runtimeDir());
        assertEquals(home, DataLayout.configDir());
        assertEquals(home.resolve("config.json"), DataLayout.configJson());
        assertEquals(home.resolve("config.toml"), DataLayout.configToml());
        assertEquals(home.resolve("mcp.json"), DataLayout.mcpJson());
    }

    // ═══════════════════════ DATA_DIR ═══════════════════════

    @Test
    void dataDirUsesSyspropOverride() {
        assertEquals(dataDir, DataLayout.dataDir());
        assertEquals(DataLayout.SOURCE_OVERRIDE, DataLayout.dataDirSource());
        assertTrue(DataLayout.dataDirExplicit());
        // 市场类数据都在 DATA_DIR 本体（market.db 直接放在里面）
        assertEquals(dataDir.resolve("market.db"), DataLayout.marketDb());
        assertEquals(dataDir.resolve("experiments.db"), DataLayout.experimentsDb());
        assertEquals(dataDir.resolve("memory"), DataLayout.memoryDir());
        assertEquals(dataDir.resolve("cache"), DataLayout.cacheDir());
        assertEquals(dataDir.resolve("analytics/v1"), DataLayout.analyticsDir());
    }

    @Test
    void dataDirResolutionOrderSyspropThenEnvThenAppDir() {
        Path app = sandbox.resolve("app");
        Path prop = sandbox.resolve("prop-data");
        Path env = sandbox.resolve("env-data");
        assertEquals(prop, DataLayout.resolveDataDir(prop.toString(), env.toString(), app).dir(),
            "sysprop 压过 env");
        assertEquals(DataLayout.SOURCE_OVERRIDE,
            DataLayout.resolveDataDir(prop.toString(), env.toString(), app).source());
        assertEquals(env, DataLayout.resolveDataDir(null, env.toString(), app).dir());
        assertEquals(DataLayout.SOURCE_OVERRIDE,
            DataLayout.resolveDataDir(null, env.toString(), app).source());
        var def = DataLayout.resolveDataDir(null, null, app);
        assertEquals(app.resolve("data"), def.dir(), "未设 → <APP_DIR>/data");
        assertEquals(DataLayout.SOURCE_APP_DIR, def.source());
        assertEquals(app.resolve("data"), DataLayout.resolveDataDir(" ", "  ", app).dir());
    }

    // ═══════════════════════ APP_DIR 探测 ═══════════════════════

    @Test
    void deployJarUnderBinUsesParentAsInstallRoot() {
        Path install = sandbox.resolve("opt/free-harness");
        var layout = DataLayout.resolveAppLayout(install.resolve("bin/free-harness.jar"), sandbox);
        assertEquals(install, layout.dir());
        assertEquals(DataLayout.APP_SOURCE_INSTALL, layout.source());
    }

    @Test
    void deployJarDirectlyInInstallRoot() {
        Path install = sandbox.resolve("opt/free-harness");
        var layout = DataLayout.resolveAppLayout(install.resolve("free-harness.jar"), sandbox);
        assertEquals(install, layout.dir());
        assertEquals(DataLayout.APP_SOURCE_INSTALL, layout.source());
    }

    @Test
    void devClassesUnderRepoResolveToRepoRoot() throws Exception {
        Path repo = sandbox.resolve("repo");
        Files.createDirectories(repo.resolve(".git"));
        Path classes = repo.resolve("free-harness-app/target/classes");
        Files.createDirectories(classes);
        var layout = DataLayout.resolveAppLayout(classes, sandbox);
        assertEquals(repo, layout.dir());
        assertEquals(DataLayout.APP_SOURCE_DEV, layout.source());
    }

    @Test
    void devJarUnderTargetIsNotDeployAndResolvesToRepoRoot() throws Exception {
        Path repo = sandbox.resolve("repo2");
        Files.createDirectories(repo.resolve(".git"));
        Path jar = repo.resolve("free-harness-app/target/dist/free-harness.jar");
        writeFile(jar, "jar");
        var layout = DataLayout.resolveAppLayout(jar, sandbox);
        assertEquals(repo, layout.dir(), "target 下的 jar = 开发态，仓库主根");
        assertEquals(DataLayout.APP_SOURCE_DEV, layout.source());
        assertFalse(DataLayout.isDeployCodeSource(jar));
    }

    @Test
    void mavenRepoJarIsDevNotDeploy() {
        Path jar = sandbox.resolve(".m2/repository/com/jujin8/free-harness-app/1.jar");
        assertFalse(DataLayout.isDeployCodeSource(jar));
        assertTrue(DataLayout.isDeployCodeSource(sandbox.resolve("opt/app/bin/free-harness.jar")));
        assertTrue(DataLayout.isDeployCodeSource(sandbox.resolve("x/dist/free-harness.jar")));
    }

    @Test
    void worktreeGitFileResolvesToMainRepoRoot() throws Exception {
        Path main = sandbox.resolve("main-repo");
        Files.createDirectories(main.resolve(".git/worktrees/wt1"));
        Path wt = sandbox.resolve("wt1");
        Files.createDirectories(wt.resolve("free-harness-app/target/classes"));
        writeFile(wt.resolve(".git"),
            "gitdir: " + main.resolve(".git/worktrees/wt1").toString().replace('\\', '/') + "\n");

        assertEquals(main, DataLayout.findRepoRoot(wt.resolve("free-harness-app/target/classes")),
            "worktree 的 .git 文件 → 指回主仓库根");
        assertEquals(main, DataLayout.findRepoRoot(wt), "worktree 根同样解析到主仓库根");
    }

    @Test
    void worktreeRelativeGitdirResolvesToMainRepoRoot() throws Exception {
        Path parent = sandbox.resolve("ws");
        Path main = parent.resolve("main");
        Files.createDirectories(main.resolve(".git/worktrees/wt2"));
        Path wt = parent.resolve("wt2");
        Files.createDirectories(wt);
        writeFile(wt.resolve(".git"), "gitdir: ../main/.git/worktrees/wt2\r\n");

        assertEquals(main, DataLayout.findRepoRoot(wt), "相对 gitdir + CRLF 也要解析");
    }

    @Test
    void jenoWsMarkerWithoutGitIsRepoRoot() throws Exception {
        Path repo = sandbox.resolve("no-git-repo");
        Files.createDirectories(repo.resolve("free-harness-app/target/classes"));
        writeFile(repo.resolve("jeno.ws.toml"), "[workspace]\n");
        assertEquals(repo, DataLayout.findRepoRoot(repo.resolve("free-harness-app/target/classes")));
    }

    @Test
    void unknownLocationFallsBackToCwd() {
        Path cwd = sandbox.resolve("somewhere");
        var layout = DataLayout.resolveAppLayout(null, cwd);
        assertEquals(cwd, layout.dir());
        assertEquals(DataLayout.APP_SOURCE_DEV, layout.source());
    }

    // ═══════════════════════ ensureLayoutDirs ═══════════════════════

    @Test
    void ensureLayoutDirsCreatesHomeLogsRuntimeAndDataDir() throws Exception {
        DataLayout.ensureLayoutDirs();
        assertTrue(Files.isDirectory(home));
        assertTrue(Files.isDirectory(home.resolve("logs")));
        assertTrue(Files.isDirectory(home.resolve("runtime")));
        assertTrue(Files.isDirectory(dataDir));
        if (posixPerms()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home)),
                "新建 HOME 收紧 0700");
        }
    }

    @Test
    void ensureLayoutDirsFailsWithClearMessageWhenDataDirNotWritable() throws Exception {
        // 跨平台模拟"不可写"：用普通文件占据 DATA_DIR 位置（createDirectories 必失败）
        Files.createDirectories(sandbox);
        Files.writeString(dataDir, "occupied");
        var e = assertThrows(IllegalStateException.class, DataLayout::ensureLayoutDirs);
        assertTrue(e.getMessage().contains("不可写"), e.getMessage());
        assertTrue(e.getMessage().contains("HARNESS_DATA_DIR"), "错误信息必须给 HARNESS_DATA_DIR 出路");
        assertFalse(e.getMessage().contains("HARNESS_APP_DIR"), "APP_DIR 已不可配置，不再提示");
    }

    // ═══════════════════════ 可写探针 / 迁移辅助 ═══════════════════════

    @Test
    void probeWritableCreatesAndCleansUp() {
        Path fresh = sandbox.resolve("not-yet/exists");
        assertEquals(DataLayout.WriteResult.OK, DataLayout.probeWritable(fresh));
        assertTrue(Files.isDirectory(fresh));
        try (var entries = Files.list(fresh)) {
            assertEquals(0, entries.count(), "探针文件必须清掉");
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test
    void probeWritableReportsNotWritable() {
        // 跨平台只读文件系统：JDK 自带的 jrt:/（Linux/macOS/Windows 都存在）。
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
    void migrateFileCarriesSqliteWalAndShm() throws Exception {
        Path from = sandbox.resolve("legacy/registry.db");
        Path to = sandbox.resolve("new/registry.db");
        writeFile(from, "main");
        writeFile(from.resolveSibling("registry.db-wal"), "committed-in-wal");
        writeFile(from.resolveSibling("registry.db-shm"), "shm");

        assertTrue(DataLayout.migrateFile(from, to));

        assertEquals("main", Files.readString(to));
        assertEquals("committed-in-wal", Files.readString(to.resolveSibling("registry.db-wal")),
            "只搬主文件会丢掉 WAL 中已提交的行");
        assertEquals("shm", Files.readString(to.resolveSibling("registry.db-shm")));
        assertFalse(Files.exists(from), "源主文件应删除");
        assertFalse(Files.exists(from.resolveSibling("registry.db-wal")), "源 WAL 应删除");
    }

    @Test
    void migrateFileLeavesExistingTargetUntouched() throws Exception {
        Path from = sandbox.resolve("legacy/market.db");
        Path to = sandbox.resolve("new/market.db");
        writeFile(from, "old");
        writeFile(to, "keep");

        assertFalse(DataLayout.migrateFile(from, to));
        assertEquals("keep", Files.readString(to));
        assertEquals("old", Files.readString(from));
    }

    private static boolean posixPerms() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }
}
