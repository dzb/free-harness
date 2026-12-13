package com.jujin.harness.infra.web;

import com.jujin.harness.infra.mcp.McpClientProvider;
import com.jujin.harness.infra.mcp.McpToolsService;
import com.jujin.harness.market.http.HttpClientFacade;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2d-1 补充契约（EgressPolicyTest/EgressIntegrationTest 之外）：
 * exact/通配/端口/大小写/userinfo、策略先于 DNS、WebFetch 拒绝 0 触网、
 * McpToolsService.load 注入 policy、旧构造默认 public。
 */
class EgressPolicyPhaseD2d1Test {

    private static EgressPolicy allow(String... hosts) {
        return new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of(hosts));
    }

    private static void assertRejected(EgressPolicy p, String url, EgressException.Reason reason) {
        var ex = assertThrows(EgressException.class,
            () -> p.check(url, EgressPolicy.Purpose.WEB_FETCH), url);
        assertEquals(reason, ex.reason(), url + " → " + ex.getMessage());
    }

    @Test
    void exactHostPortCaseQueryAndWildcardBoundaries() throws Exception {
        var exact = allow("api.example.com");
        exact.check("https://api.example.com/x", EgressPolicy.Purpose.WEB_FETCH);
        exact.check("https://API.EXAMPLE.COM:8443/x?q=1", EgressPolicy.Purpose.WEB_FETCH);
        assertRejected(exact, "https://other.example.com/x",
            EgressException.Reason.NOT_ALLOWLISTED);

        var wild = allow("*.example.com");
        wild.check("https://a.example.com/x", EgressPolicy.Purpose.WEB_FETCH);
        wild.check("https://a.b.example.com/x", EgressPolicy.Purpose.WEB_FETCH);
        assertRejected(wild, "https://example.com/x", EgressException.Reason.NOT_ALLOWLISTED);
        assertRejected(wild, "https://evilexample.com/x", EgressException.Reason.NOT_ALLOWLISTED);
        assertRejected(wild, "https://notexample.com/x", EgressException.Reason.NOT_ALLOWLISTED);
        assertRejected(wild, "https://example.com.evil.test/x",
            EgressException.Reason.NOT_ALLOWLISTED);

        // 空 allowlist：拒绝一切（不能退化为 public）
        assertRejected(allow(), "https://example.com/x", EgressException.Reason.NOT_ALLOWLISTED);
    }

    @Test
    void invalidUrlsUserinfoAndTrailingDot() {
        var p = allow("example.com");
        assertRejected(p, "not-a-url", EgressException.Reason.INVALID_URL);
        assertRejected(p, "ftp://example.com/x", EgressException.Reason.INVALID_URL);
        assertRejected(p, "https://user:pass@example.com/x",
            EgressException.Reason.INVALID_URL);
        assertRejected(p, "https://allowed.example@evil.com/x",
            EgressException.Reason.INVALID_URL);
        // trailing dot 不做归一：当前按未命中拒绝（钉住现状）
        assertRejected(p, "https://example.com./x", EgressException.Reason.NOT_ALLOWLISTED);
    }

    @Test
    void policyRunsBeforeDnsResolution() {
        // 不存在的主机：若先 DNS 会得到 SsrfException/UnknownHost；策略必须先给 NOT_ALLOWLISTED
        var p = allow("allowed.example");
        assertRejected(p, "https://does-not-resolve.invalid/x",
            EgressException.Reason.NOT_ALLOWLISTED);
    }

    @Test
    void publicPolicyInPublicObjectsAndOldConstructors() throws Exception {
        var pub = EgressPolicy.publicPolicy();
        pub.check("https://anything.test/x", EgressPolicy.Purpose.WEB_FETCH);
        assertEquals(EgressPolicy.Mode.PUBLIC, pub.mode());
        assertEquals(List.of(), pub.allow());

        // 旧 3 参 WebFetch：默认 public，SSRF 仍生效
        var old = new WebFetchService(new HttpClientFacade(1, 1, 200), null, null);
        assertThrows(SsrfGuard.SsrfException.class,
            () -> old.fetch("http://127.0.0.1/x", 1_000));

        // 旧 4 参 McpToolsService：默认 public，远程 URL 过策略（不拒绝）
        var svc = new McpToolsService(true, "",
            "{\"servers\":[{\"name\":\"r\",\"type\":\"streamable\","
                + "\"url\":\"https://remote.example/sse\"}]}", 200);
        assertDoesNotThrow(svc::enabled);
        var providers = load(svc);
        assertEquals(1, providers.size());
        assertDoesNotThrow(() -> providers.get(0).checkRemoteEgress());
    }

    @Test
    void webFetchRejectsBeforeDeepSeekOrDirectNetwork() throws Exception {
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            ex.sendResponseHeaders(200, 0);
            ex.close();
        });
        server.start();
        try {
            var base = "http://127.0.0.1:" + server.getAddress().getPort();
            var svc = new WebFetchService(new HttpClientFacade(1, 1, 200), "sk-x", base,
                allow("allowed.example"));

            var ex = assertThrows(EgressException.class,
                () -> svc.fetch("https://blocked.example/x", 1_000));
            assertEquals(EgressException.Reason.NOT_ALLOWLISTED, ex.reason());
            assertEquals(0, hits.get(), "策略拒绝时 DeepSeek/direct 都不得触网");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mcpToolsLoadPassesPolicyToProviders() throws Exception {
        var svc = new McpToolsService(true, "",
            "{\"servers\":[{\"name\":\"r\",\"type\":\"streamable\","
                + "\"url\":\"https://blocked.example/sse\"}]}", 200,
            allow("allowed.example"));

        var providers = load(svc);
        assertEquals(1, providers.size());
        var ex = assertThrows(IllegalArgumentException.class,
            () -> providers.get(0).checkRemoteEgress());
        assertTrue(ex.getMessage().contains("出口策略"), ex.getMessage());
        assertTrue(ex.getMessage().contains("白名单") || ex.getMessage().contains("not_allowlisted"),
            ex.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static List<McpClientProvider> load(McpToolsService svc) throws Exception {
        Method m = McpToolsService.class.getDeclaredMethod("load");
        m.setAccessible(true);
        return (List<McpClientProvider>) m.invoke(svc);
    }
}
