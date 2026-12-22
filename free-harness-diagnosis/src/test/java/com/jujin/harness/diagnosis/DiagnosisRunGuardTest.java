package com.jujin.harness.diagnosis;

import com.jujin.harness.market.DiagnosticContext;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 墙钟闸门：超时后阻塞中的 LLM 请求必须失败，且不得再次进入重试。 */
class DiagnosisRunGuardTest {

    @Test
    void cancelledRunDoesNotRetryAfterFirstFailure() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger hits = new AtomicInteger();
        String[] diag = new String[1];
        server.createContext("/v1/chat/completions", ex -> {
            hits.incrementAndGet();
            DiagnosisRunGuard.cancel(diag[0]);
            byte[] body = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(500, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.start();
        DiagnosticContext.set("600519", "CN");
        diag[0] = DiagnosticContext.getDiagnosisId();
        try {
            var client = new HttpLlmClient("test-key",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "test-model", 256, false, 0.3);
            DiagnosisRunGuard.arm(diag[0], 60_000);
            assertThrows(IOException.class, () -> client.chatStructured("sys", "user"));
            assertEquals(1, hits.get(), "取消后不应再重试（旧实现最多再跑 2 次退避）");
        } finally {
            DiagnosisRunGuard.clear(diag[0]);
            DiagnosticContext.clear();
            server.stop(0);
        }
    }

    @Test
    void requestTimeoutIsClampedToRemainingRunBudget() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/v1/chat/completions", ex -> {
            try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            ex.sendResponseHeaders(200, 0);
            ex.close();
        });
        server.start();
        DiagnosticContext.set("600519", "CN");
        String diagId = DiagnosticContext.getDiagnosisId();
        try {
            var client = new HttpLlmClient("test-key",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "test-model", 256, false, 0.3);
            DiagnosisRunGuard.arm(diagId, 350);
            long t0 = System.currentTimeMillis();
            assertThrows(IOException.class, () -> client.chatStructured("sys", "user"));
            long elapsed = System.currentTimeMillis() - t0;
            assertTrue(elapsed < 1500, "请求 timeout 应被剩余预算截短（实际 " + elapsed + "ms）");
            assertTrue(DiagnosisRunGuard.aborted(diagId));
        } finally {
            release.countDown();
            DiagnosisRunGuard.clear(diagId);
            DiagnosticContext.clear();
            server.stop(0);
        }
    }
}
