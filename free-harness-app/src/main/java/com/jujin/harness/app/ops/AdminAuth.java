package com.jujin.harness.app.ops;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.app.ConfigBootstrap;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * 管理端点鉴权（审计 2026-11-19 R4 · A16）。
 *
 * <p>威胁模型：平台默认只绑 loopback（freeway {@code HttpServerConfig.DEFAULT_HOST}）。
 * 一旦显式设 {@code freeway.http.server.host} 到非 loopback，{@code /api/admin/**}
 * （DataPack 导入导出）和 MCP server 管理面就暴露到局域网——这些端点能替换市场库、
 * 能登记会启动外部进程的 MCP server。
 *
 * <p>规则：
 * <ul>
 *   <li>配置了 {@value #TOKEN_KEY}（env / -D / config.json）→ <b>非 loopback</b> 客户端
 *       必须带 {@code Authorization: Bearer <token>}；loopback 客户端免 token，
 *       否则本机 Web UI 的管理按钮会全部失效。</li>
 *   <li>未配置 token → 维持现状（loopback 单机默认安全），由 {@code AgentApp}
 *       在非 loopback 绑定下启动告警。</li>
 * </ul>
 *
 * <p>反代在 loopback 上转发远程流量时会被当作本机（trust-loopback-proxy）。若这样
 * 部署，请在反代层鉴权，或把 {@link #tokenRequirementApplies} 改成对所有来源生效。
 */
public final class AdminAuth {

    public static final String TOKEN_KEY = "HARNESS_ADMIN_TOKEN";

    private final String token;

    @Inject
    public AdminAuth(SymbolSource symbols) {
        this(resolveToken(symbols));
    }

    /**
     * token 解析：{@link SymbolSource}（AppConfigLoader 合并配置）有值优先；
     * 为空时回落 {@link ConfigBootstrap#resolve} 的完整级联
     * （sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.json）。
     *
     * <p><b>为什么必须有这条兜底</b>：配置级联只认 {@code FREEWAY_*} 前缀的环境变量，
     * 裸 {@code HARNESS_ADMIN_TOKEN} 不在其中。只读 SymbolSource 时，
     * 按文档 {@code export HARNESS_ADMIN_TOKEN=xxx} 的人会得到 null token ——
     * {@link #require} 退化成 no-op 放行，**看起来配了保护其实没有**（安全语义问题，不是文档问题）。
     */
    static String resolveToken(SymbolSource symbols) {
        String fromSymbols = symbols != null ? symbols.resolve(TOKEN_KEY, null) : null;
        if (fromSymbols != null && !fromSymbols.isBlank()) return fromSymbols;
        return ConfigBootstrap.resolve(TOKEN_KEY);
    }

    /** 测试/显式构造用。 */
    AdminAuth(String token) {
        this.token = normalize(token);
    }

    public boolean configured() {
        return token != null;
    }

    /** 端点入口：false = 已写 401，调用方直接 return。 */
    public boolean require(HttpExchange ctx) throws Exception {
        if (!tokenRequirementApplies(token != null, ctx.remoteAddress())) return true;
        String header = ctx.header("Authorization", String.class).orElse("");
        if (allowsConfiguredToken(token, header)) return true;
        ctx.sendJson(401, Map.of(
            "error", "admin token required",
            "hint", "Authorization: Bearer <" + TOKEN_KEY + ">"));
        return false;
    }

    /**
     * 敏感写入口（如 /api/setup/llm 写密钥）：只允许 loopback，
     * 或已配置 token 且 Bearer 匹配——不做「未配置即放行」。
     */
    public boolean requireStrict(HttpExchange ctx) throws Exception {
        if (isLoopback(ctx.remoteAddress())) return true;
        String header = ctx.header("Authorization", String.class).orElse("");
        if (token != null && allowsConfiguredToken(token, header)) return true;
        ctx.sendJson(403, Map.of("error", "loopback or admin token required"));
        return false;
    }

    /** token 已配置时，只对非 loopback 来源生效。 */
    static boolean tokenRequirementApplies(boolean tokenConfigured, String remoteAddress) {
        return tokenConfigured && !isLoopback(remoteAddress);
    }

    /** 纯比较逻辑（供测试）：token 未配置 → 放行；否则要求 Bearer 匹配（常量时间）。 */
    static boolean allowsConfiguredToken(String token, String authorizationHeader) {
        if (token == null) return true;
        String provided = bearer(authorizationHeader);
        return provided != null
            && MessageDigest.isEqual(provided.getBytes(StandardCharsets.UTF_8),
                                     token.getBytes(StandardCharsets.UTF_8));
    }

    static String bearer(String header) {
        if (header == null) return null;
        String h = header.trim();
        if (h.length() < 7 || !h.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        String value = h.substring(7).trim();
        return value.isEmpty() ? null : value;
    }

    /** freeway 的 remoteAddress() 是 InetAddress.getHostAddress()，必为 IP 字面量；
     *  绑定 host 可能是 "localhost" 这样的名字，一并按 loopback 处理。 */
    public static boolean isLoopback(String address) {
        if (address == null) return false;
        String a = address.trim();
        if (a.equalsIgnoreCase("localhost")) return true;
        if (a.isEmpty() || !a.matches("[0-9a-fA-F:.%]+")) return false;
        try {
            return InetAddress.getByName(a).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /** 全局 /api/** 传输鉴权：loopback 信任；非 loopback 必须配置 token 且 Bearer 常量时间匹配。 */
    public boolean requireApi(HttpExchange ctx) throws Exception {
        String header = ctx.header("Authorization", String.class).orElse("");
        if (apiAllowed(token, ctx.remoteAddress(), header)) return true;
        ctx.sendJson(401, Map.of("error", "admin token required",
            "hint", "Authorization: Bearer <" + TOKEN_KEY + ">"));
        return false;
    }

    /** 纯判定（供测试/过滤器复用）：loopback 放行；非 loopback 需已配置 token 且 Bearer 匹配。 */
    public static boolean apiAllowed(String configuredToken, String remoteAddress, String header) {
        if (isLoopback(remoteAddress)) return true;
        String token = normalize(configuredToken);
        if (token == null) return false;
        return allowsConfiguredToken(token, header);
    }

    /** 非 loopback 绑定未配置 token → 返回 fail-fast 原因；loopback 或已配置返回 null。 */
    public static String bindAuthFailure(String host, String rawToken) {
        if (isLoopback(host)) return null;
        String t = normalize(rawToken);
        if (t != null) return null;
        return "拒绝以开放 API 启动：HTTP 绑定 " + host + "（非 loopback）但未配置 "
            + TOKEN_KEY + "；请设置 token 或改回 127.0.0.1";
    }

    /** 启动告警文案；null = 绑定在 loopback、无需告警。 */
    public static String exposureWarning(String host, boolean tokenConfigured) {
        if (isLoopback(host)) return null;
        return tokenConfigured
            ? "HTTP 绑定 " + host + "（非 loopback）——管理端点要求非本机来源携带 "
              + TOKEN_KEY
            : "HTTP 绑定 " + host + "（非 loopback）且未配置 " + TOKEN_KEY
              + "——/api/admin/** 与 MCP 管理端点对局域网开放！"
              + "请设置 " + TOKEN_KEY + " 或改回 loopback";
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }
}
