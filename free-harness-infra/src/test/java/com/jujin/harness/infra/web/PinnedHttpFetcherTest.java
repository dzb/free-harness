package com.jujin.harness.infra.web;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** 固定 IP 的本地 HTTP 客户端：Content-Length/chunked/体积上限。 */
class PinnedHttpFetcherTest {

    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fixed", ex -> {
            byte[] body = "hello".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/chunked", ex -> {
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write("hello ".getBytes(StandardCharsets.UTF_8));
            ex.getResponseBody().write("world".getBytes(StandardCharsets.UTF_8));
            ex.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private SsrfGuard.Target target(String path) throws Exception {
        return new SsrfGuard.Target(URI.create("http://127.0.0.1:" + port + path),
            "127.0.0.1", InetAddress.getByName("127.0.0.1"));
    }

    @Test
    void contentLengthBody() throws Exception {
        var resp = PinnedHttpFetcher.get(target("/fixed"), 2000, 1024);
        assertEquals(200, resp.status());
        assertEquals("hello", new String(resp.body(), StandardCharsets.UTF_8));
    }

    @Test
    void chunkedBody() throws Exception {
        var resp = PinnedHttpFetcher.get(target("/chunked"), 2000, 1024);
        assertEquals(200, resp.status());
        assertEquals("hello world", new String(resp.body(), StandardCharsets.UTF_8));
    }

    @Test
    void bodyLimitIsEnforced() throws Exception {
        assertThrows(java.io.IOException.class,
            () -> PinnedHttpFetcher.get(target("/fixed"), 2000, 2));
    }
}
