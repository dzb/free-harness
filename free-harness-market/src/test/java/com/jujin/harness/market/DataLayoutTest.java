package com.jujin.harness.market;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/**
 * appDataDir 启动自检 — 谁有数据谁赢，天然收敛：
 * 显式覆盖 > 安装目录自带（自包含）> $HARNESS_DATA_DIR/data 池（开发与兼容同一条规则）
 * > 兜底（部署态自包含初始化 / 开发态固定池）。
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
        // 两边都空 → 全新安装默认自包含
        assertEquals(installData(), DataLayout.resolveAppDataDir(releaseJar));
    }

    @Test
    void deployJoinsExistingUserPool() throws Exception {
        // 兼容场景：dev 已在用户池建好 1.9GB → release 加入，不重新采集
        Files.createDirectories(userPool());
        Files.writeString(userPool().resolve("market.db"), "sqlite");
        assertEquals(userPool(), DataLayout.resolveAppDataDir(releaseJar));
    }

    @Test
    void deployPrefersOwnData() throws Exception {
        // 自身有数据优先（即使用户池也有）—— 自包含语义钉死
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
        // 收敛性：release 加入用户池后，下次自检结果不变（不存在摇摆）
        Files.createDirectories(userPool());
        Files.writeString(userPool().resolve("market.db"), "sqlite");
        var first = DataLayout.resolveAppDataDir(releaseJar);
        var second = DataLayout.resolveAppDataDir(releaseJar);
        assertEquals(first, second);
        assertEquals(userPool(), first);
    }

    @Test
    void buildDirSentinelSemantics() {
        assertTrue(DataLayout.isBuildDir(Path.of("/tmp/target/x.jar")));
        assertFalse(DataLayout.isBuildDir(Path.of("/opt/free-harness/bin/free-harness.jar")));
    }

    // ── 共享/用户池（HARNESS_DATA_DIR/data）— 开发固定池与已建池兼容同一条规则 ──

    @Test
    void devUsesDataDirPoolWhenSet() {
        // HARNESS_DATA_DIR 重定向：开发态的池跟着走（原公共数据池职责并入）
        System.setProperty("harness.data.dir", dataRoot.resolve("shared").toString());
        var devJar = Path.of("/home/dzb/Projects/free-harness/free-harness-app/target/free-harness.jar");
        assertEquals(dataRoot.resolve("shared/data"), DataLayout.resolveAppDataDir(devJar));
        assertEquals(dataRoot.resolve("shared/data"), DataLayout.resolveAppDataDir(null));
    }

    @Test
    void deployUsesDataDirPoolWhenOwnDataMissing() throws Exception {
        // 部署目录没有数据、HARNESS_DATA_DIR 重定向的池已建库 → 加入它
        System.setProperty("harness.data.dir", dataRoot.resolve("shared").toString());
        Path shared = dataRoot.resolve("shared/data");
        Files.createDirectories(shared);
        Files.writeString(shared.resolve("market.db"), "sqlite");
        assertEquals(shared, DataLayout.resolveAppDataDir(releaseJar));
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
