package com.jujin.harness.diagnosis;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 轮次 3 H1：chatTurnStream 的流式许可泄漏——acquire 后 openStream 失败路径
 * （429/IO/中断）必须归还许可。泄漏满 N 次（configureGate(1) 下 1 次）即全进程
 * LLM 永久死锁。本测试用单许可闸 + 恒返 429 的假网关：旧实现第二次调用将永久
 * 阻塞（测试会超时失败），修复后两次都快速失败且闸门归位。
 */
class LlmGateLeakTest {

    @Test
    void failedStreamAttemptDoesNotLeakPermit() throws Exception {
        // 恒 429 的假网关
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch hits = new CountDownLatch(2);
        server.createContext("/v1/chat/completions", ex -> {
            hits.countDown();
            byte[] body = "{\"error\":{\"message\":\"rate limited\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(429, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.start();
        try {
            var client = new LlmClientDefault("test-key",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "test-model", 256, false, 0.3);
            // 单许可闸：泄漏一次即第二次调用死锁
            LlmClientDefault.configureGate(1);

            List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", "hi"));
            for (int i = 0; i < 2; i++) {
                long t0 = System.currentTimeMillis();
                assertThrows(Exception.class,
                    () -> client.chatTurnStream(messages, List.of(), null),
                    "第 " + (i + 1) + " 次流式调用应快速失败（429）");
                long elapsed = System.currentTimeMillis() - t0;
                assertTrue(elapsed < 10_000, "第 " + (i + 1) + " 次调用 " + elapsed
                    + "ms——超 10s 说明许可泄漏死锁（H1 回归）");
            }
            assertTrue(hits.await(1, TimeUnit.SECONDS), "两次请求都应到达网关");
        } finally {
            server.stop(0);
        }
    }
}
