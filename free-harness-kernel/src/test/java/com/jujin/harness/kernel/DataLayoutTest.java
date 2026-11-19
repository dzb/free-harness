package com.jujin.harness.kernel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/**
 * appDataDir 启动自检 — 按启动方式定死，不探查目录状态：
 * 显式覆盖 {@code HARNESS_APP_DIR} > 部署态恒 {@code <install>/data}（自包含，
 * 用户池有没有库都不参与） / 开发态恒 {@code $HARNESS_DATA_DIR/data}。
 */
class DataLayoutTest {

    @TempDir
    Path dataRoot;

    private Path releaseJar;

    @BeforeEach
    void sandbox() throws Exception {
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

    @Test
    void freshDeployDefaultsToSelfContained() {
        // 两边都空 → 全新安装自包含
        assertEquals(installData(), DataLayout.resolveAppDataDir(releaseJar));
    }

    @Test
    void deployIgnoresDataDirPool() throws Exception {
        // 部署态不看用户池：用户池已建 1.9GB 库也不加入，只认安装目录（自包含）
        Files.createDirectories(userPool());
        Files.writeString(userPool().resolve("market.db"), "sqlite");
        assertEquals(installData(), DataLayout.resolveAppDataDir(releaseJar),
            "部署态恒自包含 — 不得静默借用开发池");
    }

    @Test
    void deployPrefersOwnData() throws Exception {
        // 自身有数据时同样是它（与 deployIgnoresDataDirPool 一起把自包含语义钉死）
        Files.createDirectories(installData());
        Files.writeString(installData().resolve("market.db"), "sqlite");
        Files.createDirectories(userPool());
        Files.writeString(userPool().resolve("market.db"), "sqlite");
        assertEquals(installData(), DataLayout.resolveAppDataDir(releaseJar));
    }

    @Test
    void devAlwaysUsesUserPool() {
        var devJar = Path.of("/home/dzb/Projects/free-harness/free-harness-app/target/free-harness.jar");
        assertEquals(userPool(), DataLayout.resolveAppDataDir(devJar),
            "构建目录会被 mvn clean 清空 — 数据永不落入 target/");
    }

    @Test
    void classesRunUsesUserPool() {
        // IDE / mvn exec：无 JAR → 用户级固定池
        assertEquals(userPool(), DataLayout.resolveAppDataDir(null));
    }

    @Test
    void selfCheckConverges() throws Exception {
        // 收敛性：用户池有库时反复自检也不改变落点（部署态恒 install/data，不存在摇摆）
        Files.createDirectories(userPool());
        Files.writeString(userPool().resolve("market.db"), "sqlite");
        var first = DataLayout.resolveAppDataDir(releaseJar);
        var second = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(first, second);
        assertEquals(installData(), first);
    }

    @Test
    void buildDirSentinelSemantics() {
        assertTrue(DataLayout.isBuildDir(Path.of("/tmp/target/x.jar")));
        assertFalse(DataLayout.isBuildDir(Path.of("/opt/free-harness/bin/free-harness.jar")));
    }

    // ── 共享/用户池（HARNESS_DATA_DIR/data）— 仅开发态 ──

    @Test
    void devUsesDataDirPoolWhenSet() {
        // HARNESS_DATA_DIR 重定向：开发态的池跟着走
        System.setProperty("harness.data.dir", dataRoot.resolve("shared").toString());
        var devJar = Path.of("/home/dzb/Projects/free-harness/free-harness-app/target/free-harness.jar");
        assertEquals(dataRoot.resolve("shared/data"), DataLayout.resolveAppDataDir(devJar));
        assertEquals(dataRoot.resolve("shared/data"), DataLayout.resolveAppDataDir(null));
    }

    @Test
    void deployIgnoresRedirectedDataDirPool() throws Exception {
        // 部署 jar + 重定向的用户池已有库 + 安装目录无库 → 仍返回 <install>/data
        System.setProperty("harness.data.dir", dataRoot.resolve("shared").toString());
        Path shared = dataRoot.resolve("shared/data");
        Files.createDirectories(shared);
        Files.writeString(shared.resolve("market.db"), "sqlite");
        assertEquals(installData(), DataLayout.resolveAppDataDir(releaseJar));
    }

    @Test
    void deployPrefersOwnDataOverDataDirPool() throws Exception {
        // 自包含语义不变：安装目录自身有数据时，HARNESS_DATA_DIR 池不生效
        System.setProperty("harness.data.dir", dataRoot.resolve("shared").toString());
        Path shared = dataRoot.resolve("shared/data");
        Files.createDirectories(shared);
        Files.writeString(shared.resolve("market.db"), "sqlite");
        Files.createDirectories(installData());
        Files.writeString(installData().resolve("market.db"), "sqlite");
        assertEquals(installData(), DataLayout.resolveAppDataDir(releaseJar));
    }
}
