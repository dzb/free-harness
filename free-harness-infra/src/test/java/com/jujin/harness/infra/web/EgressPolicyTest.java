package com.jujin.harness.infra.web;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 出口策略：public/allowlist/通配/大小写/非法 URL/userinfo。 */
class EgressPolicyTest {

    private static EgressPolicy allow(String... hosts) {
        return new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of(hosts));
    }

    @Test
    void publicAllowsAnythingValid() throws Exception {
        var p = EgressPolicy.publicPolicy();
        p.check("https://example.com/a", EgressPolicy.Purpose.WEB_FETCH);
        p.check("http://10.0.0.1/x", EgressPolicy.Purpose.MCP_REMOTE);   // SSRF 由 SsrfGuard 负责
        assertEquals(EgressPolicy.Mode.PUBLIC, p.mode());
    }

    @Test
    void allowlistExactHost() throws Exception {
        var p = allow("api.example.com");
        p.check("https://api.example.com/x", EgressPolicy.Purpose.WEB_FETCH);
        var ex = assertThrows(EgressException.class,
            () -> p.check("https://other.example.com/x", EgressPolicy.Purpose.WEB_FETCH));
        assertEquals(EgressException.Reason.NOT_ALLOWLISTED, ex.reason());
    }

    @Test
    void wildcardMatchesSubdomainsButNotApexOrLookalike() throws Exception {
        var p = allow("*.example.com");
        p.check("https://a.example.com/x", EgressPolicy.Purpose.WEB_FETCH);
        p.check("https://a.b.example.com/x", EgressPolicy.Purpose.WEB_FETCH);
        assertThrows(EgressException.class,
            () -> p.check("https://example.com/x", EgressPolicy.Purpose.WEB_FETCH));
        assertThrows(EgressException.class,
            () -> p.check("https://example.com.evil.test/x", EgressPolicy.Purpose.WEB_FETCH));
        assertThrows(EgressException.class,
            () -> p.check("https://notexample.com/x", EgressPolicy.Purpose.WEB_FETCH));
    }

    @Test
    void caseInsensitive() throws Exception {
        var p = new EgressPolicy(EgressPolicy.Mode.ALLOWLIST, List.of("API.Example.COM"));
        p.check("https://api.example.com/x", EgressPolicy.Purpose.MCP_REMOTE);
        p.check("https://API.EXAMPLE.COM/x", EgressPolicy.Purpose.MCP_REMOTE);
    }

    @Test
    void emptyAllowDeniesAll() {
        var p = allow();
        assertThrows(EgressException.class,
            () -> p.check("https://example.com", EgressPolicy.Purpose.WEB_FETCH));
    }

    @Test
    void invalidUrlsAndUserinfoRejected() {
        var p = EgressPolicy.publicPolicy();
        var noHost = assertThrows(EgressException.class,
            () -> p.check("not-a-url", EgressPolicy.Purpose.WEB_FETCH));
        assertEquals(EgressException.Reason.INVALID_URL, noHost.reason());
        assertThrows(EgressException.class,
            () -> p.check("ftp://example.com/x", EgressPolicy.Purpose.WEB_FETCH));
        assertThrows(EgressException.class,
            () -> p.check("https://user:pass@example.com/x", EgressPolicy.Purpose.WEB_FETCH));
    }

    @Test
    void configParsingFromSymbols() throws Exception {
        var p = new EgressPolicy("allowlist", "api.example.com, *.trusted.test");
        assertEquals(EgressPolicy.Mode.ALLOWLIST, p.mode());
        assertEquals(2, p.allow().size());
        p.check("https://x.trusted.test/a", EgressPolicy.Purpose.WEB_FETCH);

        var def = new EgressPolicy((String) null, (String) null);
        assertEquals(EgressPolicy.Mode.PUBLIC, def.mode());
        def.check("https://anything.test", EgressPolicy.Purpose.WEB_FETCH);
    }
}
