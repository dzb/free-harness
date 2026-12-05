package com.jujin.harness.infra.web;

import org.junit.jupiter.api.Test;
import java.net.InetAddress;
import static org.junit.jupiter.api.Assertions.*;

/** SSRF 守卫单测 — 保留段黑名单 + 过渡前缀镜像（Tianshu issue #116 的教训）。 */
class SsrfGuardTest {

    private static void assertBlocked(String url) {
        assertThrows(SsrfGuard.SsrfException.class, () -> SsrfGuard.assertPublicUrl(url),
            "should be blocked: " + url);
    }

    private static void assertAllowed(String url) {
        assertDoesNotThrow(() -> SsrfGuard.assertPublicUrl(url), "should pass: " + url);
    }

    @Test
    void schemeAndHostValidation() {
        assertBlocked("file:///etc/passwd");
        assertBlocked("ftp://example.com/x");
        assertBlocked("not a url");
        assertBlocked("http://localhost/x");
        assertBlocked("http://localhost:8080/api");
        assertBlocked("http://app.localhost/x");
        assertBlocked("http://svc.internal/x");
        assertBlocked("http://myhost.local/x");
    }

    @Test
    void reservedIpv4Blocked() {
        assertBlocked("http://127.0.0.1/x");
        assertBlocked("http://10.0.0.5/x");
        assertBlocked("http://192.168.1.1/x");
        assertBlocked("http://172.16.0.9/x");
        assertBlocked("http://169.254.169.254/latest/meta-data/");  // 云元数据
        assertBlocked("http://100.64.1.1/x");
        assertBlocked("http://0.0.0.0/x");
    }

    @Test
    void publicIpv4Allowed() {
        assertAllowed("https://api.deepseek.com/tools/search");
        assertAllowed("http://8.8.8.8/dns-query");
        assertAllowed("https://finance.sina.com.cn/realstock/company/sh600519/nc.shtml");
    }

    @Test
    void ipv4MappedIpv6Blocked() {
        // issue #116：mapped 拼写镜像进 v4 表 — 不挡即达云元数据
        assertBlocked("http://[::ffff:169.254.169.254]/latest/meta-data/");
        assertBlocked("http://[::ffff:127.0.0.1]/x");
        assertBlocked("http://[::ffff:10.0.0.1]/x");
    }

    @Test
    void ipv4MappedPublicAllowed() {
        // 整段禁用会误伤公网字面量 — 逐段镜像才正确
        assertAllowed("http://[::ffff:8.8.8.8]/x");
    }

    @Test
    void nat64AndTranslatedPrefixesBlocked() {
        assertBlocked("http://[64:ff9b::169.254.169.254]/x");
        assertBlocked("http://[::ffff:0:169.254.169.254]/x");  // translated
    }

    @Test
    void ipv4CompatibleIpv6Blocked() throws Exception {
        // ::a.b.c.d 前 96 位全零；不是 IPv4-mapped，但低位仍是 IPv4
        assertTrue(SsrfGuard.isReserved(InetAddress.getByName("::169.254.169.254")));
        assertTrue(SsrfGuard.isReserved(InetAddress.getByName("::192.168.1.1")));
        assertFalse(SsrfGuard.isReserved(InetAddress.getByName("::8.8.8.8")));
    }

    @Test
    void ipv6ReservedRangesBlocked() {
        assertBlocked("http://[fc00::1]/x");       // ULA
        assertBlocked("http://[fd12:3456::1]/x");  // ULA
        assertBlocked("http://[2001:db8::1]/x");   // 文档段
        assertBlocked("http://[ff02::1]/x");       // 组播
    }
}
