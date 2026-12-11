package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TuiApiClient：GET/POST、admin token、health、非 200、流与 baseUrl 归一。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class TuiApiClientTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> authHeader = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", ex -> {
            authHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/healthz", ex -> {
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.createContext("/echo", ex -> {
            var raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = (raw.isEmpty() ? "{}" : raw).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/bad", ex -> {
            byte[] body = "boom".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(400, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/stream", ex -> {
            byte[] body = "data: 1\n".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void stop() {
        System.clearProperty("HARNESS_ADMIN_TOKEN");
        if (server != null) server.stop(0);
    }

    @Test
    void baseUrlAndGetAndAuth() throws Exception {
        System.setProperty("HARNESS_ADMIN_TOKEN", "tok-1");
        var client = new TuiApiClient(baseUrl);
        assertEquals(baseUrl.substring(0, baseUrl.length() - 1), client.baseUrl(),
            "baseUrl 去尾斜杠");

        assertEquals("hello", client.getRaw("/ok"));
        assertEquals("Bearer tok-1", authHeader.get(), "带 admin token");

        assertTrue(client.healthCheck());
    }

    @Test
    void postJsonRoundTripAndNon200() throws Exception {
        var client = new TuiApiClient(baseUrl);
        Map<String, Object> echo = client.postJson("/echo", Map.of("a", 1));
        assertEquals(1, ((Number) echo.get("a")).intValue());
        assertEquals(1, echo.size(), "POST 发送 JSON 对象");

        var ex = assertThrows(IllegalStateException.class,
            () -> client.postJson("/bad", Map.of("a", 1)));
        assertTrue(ex.getMessage().contains("HTTP 400"), ex.getMessage());
        assertTrue(ex.getMessage().contains("boom"));
    }

    @Test
    void postJsonRawKeepsErrorBody() throws Exception {
        var client = new TuiApiClient(baseUrl);
        var resp = client.postJsonRaw("/bad");
        assertEquals(400, resp.statusCode(), "原始响应不抛异常");
        assertEquals("boom", resp.body());
    }

    @Test
    void getRawNon200Throws() {
        var client = new TuiApiClient(baseUrl);
        var ex = assertThrows(IllegalStateException.class, () -> client.getRaw("/bad"));
        assertEquals("HTTP 400", ex.getMessage());
    }

    @Test
    void streamsExposeInputStreams() throws Exception {
        var client = new TuiApiClient(baseUrl);
        var stream = client.openStream(client.baseUrl() + "/stream", Duration.ofSeconds(5));
        assertEquals(200, stream.statusCode());
        try (InputStream in = stream.body()) {
            assertEquals("data: 1\n", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        var posted = client.postStream("/echo", Map.of("k", "v"), Duration.ofSeconds(5));
        assertEquals(200, posted.statusCode());
        try (InputStream in = posted.body()) {
            assertEquals("{\"k\":\"v\"}",
                new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void healthCheckFalseWhenBackendDown() {
        var client = new TuiApiClient("http://127.0.0.1:1");
        assertFalse(client.healthCheck());
    }
}
