package com.jujin.harness.infra.web;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * SSRF 守卫 — 吸收自 Tianshu `net/ssrf.ts`。
 *
 * <p>保留段 IPv4/IPv6 黑名单，含**过渡前缀镜像**：IPv4-mapped（::ffff:0:0/96）、
 * IPv4-translated、NAT64（64:ff9b::/96）、6to4（2002::/16）的低 32 位都承载 IPv4
 * 主机——不镜像的话 `::ffff:0:169.254.169.254` 会绕过检查打到云元数据服务
 * （Tianshu issue #116）。整段禁用会误伤 `::ffff:8.8.8.8` 这类公网字面量，
 * 因此逐段镜像而非整个前缀拒绝。</p>
 *
 * <p>对 LLM 决定的 URL 必须启用：web 工具拿到的 url 参数来自模型输出，
 * 属不可信输入。</p>
 */
public final class SsrfGuard {

    private SsrfGuard() {}

    private static final String[][] RESERVED_IPV4 = {
        {"0.0.0.0", "8"}, {"10.0.0.0", "8"}, {"100.64.0.0", "10"}, {"127.0.0.0", "8"},
        {"169.254.0.0", "16"}, {"172.16.0.0", "12"}, {"192.0.0.0", "24"}, {"192.0.2.0", "24"},
        {"192.168.0.0", "16"}, {"198.18.0.0", "15"}, {"198.51.100.0", "24"},
        {"203.0.113.0", "24"}, {"224.0.0.0", "4"}, {"240.0.0.0", "4"},
    };

    /**
     * 解析结果：调用方必须连接 {@link #address()}，不能再用原 URL 让 HttpClient 重新解析，
     * 否则校验与连接之间可被 DNS rebinding 换掉目标 IP。
     */
    public record Target(java.net.URI uri, String host, InetAddress address) {}

    /** 解析并校验；分两次解析的调用方应改用 {@link #resolvePublic} 并固定地址。 */
    public static void assertPublicUrl(String url) throws SsrfException {
        resolvePublic(url);
    }

    /** 解析公网 URL 并返回一个已校验、可直接固定连接的地址。 */
    public static Target resolvePublic(String url) throws SsrfException {
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (Exception e) {
            throw new SsrfException("URL 无法解析");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equals("http") || scheme.equals("https")))
            throw new SsrfException("仅允许 http/https");
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new SsrfException("缺少 host");
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".internal")
            || host.endsWith(".local"))
            throw new SsrfException("内网主机名被拒绝: " + host);

        InetAddress[] addrs;
        try {
            addrs = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new SsrfException("主机不可解析: " + host);
        }
        for (InetAddress addr : addrs) {
            if (isReserved(addr)) throw new SsrfException("保留地址被拒绝: " + addr.getHostAddress());
        }
        return new Target(uri, host, addrs[0]);
    }

    static boolean isReserved(InetAddress addr) {
        byte[] b = addr.getAddress();
        if (b.length == 4) return matchesV4(b);

        // IPv6：逐过渡前缀提取内嵌 IPv4 的 32 位再校验（镜像 v4 保留段）
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress()
            || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()) return true;

        // IPv4-mapped ::ffff:0:0/96：bytes 0-9 零 + ffff，IPv4 在 bytes 12-15
        if (isPrefix(b, 0, new int[]{0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0xff,0xff}))
            return matchesV4(new byte[]{b[12], b[13], b[14], b[15]});
        // IPv4-translated ::ffff:0:0:0/96（RFC 6052/SIIT）：0×8 + ffff + 0,0，IPv4 在 bytes 12-15
        if (isPrefix(b, 0, new int[]{0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0xff,0xff,0x00,0x00}))
            return matchesV4(new byte[]{b[12], b[13], b[14], b[15]});
        // IPv4-compatible ::a.b.c.d（::/96）：前 96 位全零，低 32 位仍是 IPv4；
        // ::/::1 已被 any/loopback 覆盖，这里只拦 ::169.254.169.254 这类内嵌私网。
        if (isPrefix(b, 0, new int[]{0,0,0,0,0,0,0,0,0,0,0,0}))
            return matchesV4(new byte[]{b[12], b[13], b[14], b[15]});
        // NAT64 64:ff9b::/96：IPv4 在 bytes 12-15
        if (isPrefix(b, 0, new int[]{0x00,0x64,0xff,0x9b,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00}))
            return matchesV4(new byte[]{b[12], b[13], b[14], b[15]});
        // 6to4 2002::/16：IPv4 直接内嵌在 bytes 2-5
        if (isPrefix(b, 0, new int[]{0x20,0x02}))
            return matchesV4(new byte[]{b[2], b[3], b[4], b[5]});
        // ULA fc00::/7（fc/fd）—— 内网地址，不可作为公网抓取目标
        if ((b[0] & 0xFE) == 0xFC) return true;
        // 文档段 2001:db8::/32 —— 不可路由，避免被当成公网字面量
        if (isPrefix(b, 0, new int[]{0x20,0x01,0x0d,0xb8})) return true;
        // 组播 ff00::/8
        if ((b[0] & 0xFF) == 0xFF) return true;
        return false;
    }

    private static boolean isPrefix(byte[] b, int off, int[] prefix) {
        if (b.length < off + prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if ((b[off + i] & 0xFF) != prefix[i]) return false;
        }
        return true;
    }

    private static boolean matchesV4(byte[] b) {
        long ip = ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16)
            | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);
        for (String[] range : RESERVED_IPV4) {
            long network = v4ToLong(range[0]);
            int prefix = Integer.parseInt(range[1]);
            long mask = prefix == 0 ? 0L : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
            if ((ip & mask) == (network & mask)) return true;
        }
        return false;
    }

    private static long v4ToLong(String dotted) {
        String[] parts = dotted.split("\\.");
        long v = 0;
        for (String p : parts) v = (v << 8) | (Long.parseLong(p) & 0xFF);
        return v;
    }

    public static final class SsrfException extends Exception {
        public SsrfException(String msg) { super(msg); }
    }
}
