package com.jujin.harness.market.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Assumptions;

/**
 * 共享 IP 配额礼貌闸（2026-09 封禁复盘·因二）：限流器是"进程内"的 ——
 * 测试 JVM 与在跑的后端各自守 500ms，合并即 4 req/s 破功。
 * 检测到后端存活时 live 上游用例 assumption-skip，不与之抢配额。
 */
public final class UpstreamCourtesy {

    private UpstreamCourtesy() {}

    public static void assumeNoLiveBackend() {
        boolean live = false;
        String port = null;
        try {
            // 与后端同一套易失目录解析（XDG_RUNTIME_DIR 存在时 port 在 tmpfs）
            Path f = com.jujin.harness.kernel.DataLayout.ephemeralDir().resolve("http.port");
            if (!Files.exists(f)) return;
            port = Files.readString(f).trim();
            if (port.isEmpty() || !port.chars().allMatch(Character::isDigit)) return;
            var req = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/healthz"))
                .timeout(Duration.ofSeconds(2)).GET().build();
            var resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            live = resp.statusCode() == 200;
        } catch (Exception ignored) {
            /* 探测失败 = 后端不在, 照常跑 */
        }
        // assumption 必须在 try 之外: TestAbortedException 会被上面的兜底 catch 吞掉(实测)
        org.junit.jupiter.api.Assumptions.assumeTrue(!live,
            "backend live on :" + port + " — skip live upstream test (shared IP quota)");
    }
}
