package com.jujin.harness.data;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;


/**
 * appDataDir 启动自检 — 一次设置路径变量，后续读写全走它：
 * 部署态自身有数据优先 / 加入已有用户池（兼容）/ 全新安装默认自包含；
 * 开发态恒用户级固定池（构建目录会被 mvn clean 清空）。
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
}
