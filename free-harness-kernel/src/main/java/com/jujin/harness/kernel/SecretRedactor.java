package com.jujin.harness.kernel;

import java.net.URI;
import java.util.regex.Pattern;

/** 敏感值脱敏（日志/审计复用）：Bearer、token/api_key/password、sk-。 */
public final class SecretRedactor {

    private static final Pattern BEARER =
        Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern QUOTED = Pattern.compile(
        "(?i)(\"?(?:access_token|refresh_token|client_secret|token|api[_-]?key|password|passwd|secret)\"?\\s*[=:]\\s*)\"(?:[^\"\\\\]|\\\\.)*\"");
    private static final Pattern KV = Pattern.compile(
        "(?i)\\b(access_token|refresh_token|client_secret|token|api[_-]?key|password|passwd|secret)\\b\\s*[=:]\\s*[^\\s,;\"'&]+");
    private static final Pattern SK = Pattern.compile("\\bsk-[A-Za-z0-9_-]{6,}");

    private SecretRedactor() {}

    public static String redact(String text) {
        if (text == null || text.isEmpty()) return text;
        String out = BEARER.matcher(text).replaceAll("Bearer ***");
        out = QUOTED.matcher(out).replaceAll("$1\"***\"");
        out = KV.matcher(out).replaceAll("$1=***");
        out = SK.matcher(out).replaceAll("sk-***");
        return out;
    }

    /** 日志用 URL：只保留 scheme://host/path（去掉 query/fragment/userinfo）。 */
    public static String urlForLog(String raw) {
        if (raw == null || raw.isBlank()) return "";
        try {
            URI u = URI.create(raw.strip());
            if (u.getScheme() == null || u.getHost() == null) return redact(raw);
            String path = u.getPath() == null ? "" : u.getPath();
            return u.getScheme() + "://" + u.getHost() + path;
        } catch (RuntimeException e) {
            return redact(raw);
        }
    }
}
