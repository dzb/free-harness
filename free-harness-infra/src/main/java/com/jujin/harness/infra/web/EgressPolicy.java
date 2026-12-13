package com.jujin.harness.infra.web;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 出口策略（D2d-1）：仅对不可信 web/MCP 出口做 allowlist；默认 public 保持现状。
 *
 * <p>不替代 {@link SsrfGuard}：allowlist 先于 DNS/SSRF 判定；public 模式再走 SSRF。
 */
public final class EgressPolicy {

    public enum Purpose { WEB_FETCH, MCP_REMOTE }

    public enum Mode {
        PUBLIC, ALLOWLIST;

        static Mode parse(String raw) {
            if (raw == null || raw.isBlank()) return PUBLIC;
            return "allowlist".equalsIgnoreCase(raw.strip()) ? ALLOWLIST : PUBLIC;
        }
    }

    private final Mode mode;
    private final List<String> allow;

    @com.jujin.freeway.ioc.annotation.Inject
    public EgressPolicy(
        @com.jujin.freeway.ioc.annotation.Symbol("${network.egress.mode:public}") String mode,
        @com.jujin.freeway.ioc.annotation.Symbol("${network.egress.allow:}") String allow) {
        this(Mode.parse(mode), split(allow));
    }

    public EgressPolicy(Mode mode, List<String> allow) {
        this.mode = mode == null ? Mode.PUBLIC : mode;
        var list = new ArrayList<String>();
        if (allow != null) {
            for (String a : allow) {
                if (a == null) continue;
                String s = a.strip().toLowerCase(Locale.ROOT);
                if (!s.isEmpty()) list.add(s);
            }
        }
        this.allow = List.copyOf(list);
    }

    public static EgressPolicy publicPolicy() {
        return new EgressPolicy(Mode.PUBLIC, List.of());
    }

    public Mode mode() { return mode; }
    public List<String> allow() { return allow; }

    /**
     * 校验出口 URL：public 模式直接放行；allowlist 模式只放行匹配 host。
     *
     * @throws EgressException not_allowlisted / invalid_url
     */
    public void check(String url, Purpose purpose) throws EgressException {
        URI uri;
        try {
            uri = URI.create(url == null ? "" : url.strip());
        } catch (RuntimeException e) {
            throw new EgressException(EgressException.Reason.INVALID_URL, "非法 URL");
        }
        if (uri.getScheme() == null || uri.getHost() == null
            || !(uri.getScheme().equalsIgnoreCase("http")
                || uri.getScheme().equalsIgnoreCase("https"))) {
            throw new EgressException(EgressException.Reason.INVALID_URL, "非法 URL");
        }
        if (uri.getUserInfo() != null) {
            throw new EgressException(EgressException.Reason.INVALID_URL, "URL 不允许包含用户信息");
        }
        if (mode == Mode.PUBLIC) return;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        for (String entry : allow) {
            if (matches(host, entry)) return;
        }
        throw new EgressException(EgressException.Reason.NOT_ALLOWLISTED,
            "host 不在出口白名单: " + host + "（purpose=" + purpose + "）");
    }

    /** 精确 host 或 {@code *.domain}（匹配其子域，不匹配 apex）。 */
    static boolean matches(String host, String entry) {
        if (entry.startsWith("*.")) {
            String suffix = entry.substring(1);   // ".domain"
            return host.endsWith(suffix) && host.length() > suffix.length();
        }
        return host.equals(entry);
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        var out = new ArrayList<String>();
        for (String s : csv.split(",")) {
            if (!s.isBlank()) out.add(s.strip());
        }
        return out;
    }
}
