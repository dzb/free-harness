package com.jujin.harness.app;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 打包默认快照（轮次 7 安全审计）：本机单用户部署 CORS 必须**默认关闭**——
 * allow-all 使浏览器任意标签页可跨域读 /api/chat|profile|memory 并驱动 agent。
 * 重启用走 FREEWAY_HTTP_CORS_ENABLED=true（env/-D 优先于本快照）。
 */
class CorsSnapshotTest {

    @Test
    void packagedDefaultsDisableCors() throws Exception {
        var url = CorsSnapshotTest.class.getClassLoader().getResource("application.properties");
        assertNotNull(url, "application.properties 必须在测试 classpath 上");
        String text = Files.readString(Path.of(url.toURI()));
        assertTrue(text.contains("freeway.http.cors.enabled=false"),
            "打包默认必须关闭 CORS（防 drive-by 跨域驱动 agent）——如需改动先过安全评审");
    }
}
