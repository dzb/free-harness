package com.jujin.harness.infra.web;

import com.jujin.harness.market.http.HttpClientFacade;

import com.jujin.harness.infra.mcp.McpClientProvider;
import com.jujin.harness.infra.mcp.McpServerConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 接线分支：allowlist 在触网前拒绝；public 仍走 SSRF（行为不变）。 */
class EgressIntegrationTest {

    private static HttpClientFacade http() {
        return new HttpClientFacade(1, 1, 200);
    }

    @Test
    void webFetchAllowlistRejectsBeforeAnyFetch() {
        var svc = new WebFetchService(http(), null, null,
            new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of()));
        var ex = assertThrows(EgressException.class,
            () -> svc.fetch("https://8.8.8.8/x", 1_000));
        assertEquals(EgressException.Reason.NOT_ALLOWLISTED, ex.reason());
    }

    @Test
    void webFetchAllowlistRejectsBeforeDnsResolution() {
        var svc = new WebFetchService(http(), null, null,
            new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of("allowed.example")));
        var ex = assertThrows(EgressException.class,
            () -> svc.fetch("https://does-not-resolve.invalid/x", 1_000));
        assertEquals(EgressException.Reason.NOT_ALLOWLISTED, ex.reason(),
            "策略拒绝必须发生在 DNS/SSRF 前");
    }

    @Test
    void publicPolicyStillAppliesSsrf() {
        var svc = new WebFetchService(http(), null, null, EgressPolicy.publicPolicy());
        assertThrows(SsrfGuard.SsrfException.class,
            () -> svc.fetch("http://127.0.0.1/x", 1_000),
            "public 模式不得放宽 SSRF");
    }

    @Test
    void webToolReturnsRejectedMessage() throws Exception {
        var creds = new SearchCredentials("", null, "ddg", "true");
        var svc = new WebToolsService(null, creds, null,
            new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of()));
        String out = svc.execute("web_fetch", com.jujin.freeway.commons.json.JsonUtils
            .parseObject("{\"url\":\"https://8.8.8.8/x\"}"));
        assertTrue(out.startsWith("URL 被拒绝"), out);
        assertTrue(out.contains("白名单") || out.contains("not_allowlisted"), out);
    }

    @Test
    void remoteMcpEgressRejectedWithClearReason() {
        var cfg = new McpServerConfig("t", McpServerConfig.Transport.STREAMABLE,
            "https://blocked.example.com/sse", null,
            List.of(), java.util.Map.of(), java.util.Map.of(), true);
        var provider = new McpClientProvider(cfg,
            new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of("api.example.com")));
        var ex = assertThrows(IllegalArgumentException.class, provider::checkRemoteEgress);
        assertTrue(ex.getMessage().contains("出口策略"), ex.getMessage());
    }

    @Test
    void remoteMcpPublicPolicyStaysUnchanged() {
        var cfg = new McpServerConfig("t", McpServerConfig.Transport.STREAMABLE,
            "https://api.example.com/sse", null,
            List.of(), java.util.Map.of(), java.util.Map.of(), true);
        var provider = new McpClientProvider(cfg);   // 旧构造 = public
        assertDoesNotThrow(provider::checkRemoteEgress);
    }
}
