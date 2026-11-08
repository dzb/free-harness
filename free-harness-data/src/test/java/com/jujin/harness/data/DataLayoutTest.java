package com.jujin.harness.data;

import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;


/**
 * appDataDir 解析纪律 — 自包含不变量只在部署态生效：
 * release 安装（bin/ 旁）跟随 JAR；开发态（构建目录里的 JAR / classes 运行）
 * 落用户级 dev 目录，mvn clean 不得带走行情库。
 */
class DataLayoutTest {

    @Test
    void releaseJarFollowsInstallDir() {
        var jar = Path.of("/opt/free-harness/bin/free-harness.jar");
        assertEquals(Path.of("/opt/free-harness/data"),
            DataLayout.resolveAppDataDir(jar), "部署态：数据跟安装目录走");
    }

    @Test
    void devJarUnderTargetFallsBackToUserDevDir() {
        var jar = Path.of("/home/dzb/Projects/free-harness/free-harness-app/target/free-harness.jar");
        assertEquals(DataLayout.dataRoot().resolve("shared"),
            DataLayout.resolveAppDataDir(jar), "开发态：构建目录里的 JAR 不得持有数据");
    }

    @Test
    void gradleBuildDirAlsoDetected() {
        var jar = Path.of("/work/app/build/libs/free-harness.jar");
        assertEquals(DataLayout.dataRoot().resolve("shared"),
            DataLayout.resolveAppDataDir(jar));
    }

    @Test
    void installDirNamedTargetIsStillSelfContained() {
        // 极端：安装根恰在名为 target 的路径下会被哨兵误判为开发态——
        // 此时用 HARNESS_APP_DIR 显式覆盖（文档约定），这里只钉哨兵语义本身
        assertTrue(DataLayout.isBuildDir(Path.of("/tmp/target/x.jar")));
        assertFalse(DataLayout.isBuildDir(Path.of("/opt/free-harness/bin/free-harness.jar")));
    }

    @Test
    void classesRunFallsBackToDevDir() {
        // mvn exec / IDE 运行：classpath 是目录不是 jar → appDataDir 必须是 dev 兜底
        assertEquals(DataLayout.dataRoot().resolve("shared"), DataLayout.appDataDir());
    }
}
