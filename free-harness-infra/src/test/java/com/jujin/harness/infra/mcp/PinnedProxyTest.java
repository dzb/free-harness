package com.jujin.harness.infra.mcp;

import com.jujin.harness.infra.web.SsrfGuard;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** loopback 固定目标代理：SDK 走代理时仍能完成普通 HTTP 请求。 */
class PinnedProxyTest {

    private HttpServer server;
    private PinnedProxy proxy;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ping", ex -> {
            byte[] body = "pong".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        int port = server.getAddress().getPort();
        var target = new SsrfGuard.Target(URI.create("http://127.0.0.1:" + port + "/ping"),
            "127.0.0.1", InetAddress.getByName("127.0.0.1"));
        proxy = PinnedProxy.start(target);
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) proxy.close();
        if (server != null) server.stop(0);
    }

    @Test
    void httpThroughPinnedProxy() throws Exception {
        int port = server.getAddress().getPort();
        HttpClient client = HttpClient.newBuilder().proxy(proxy.selector()).build();
        var resp = client.send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/ping")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        assertEquals("pong", resp.body());
    }
}
