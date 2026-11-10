package com.jujin.harness.market.mcp;

import java.util.List;
import java.util.Map;

/**
 * MCP server 配置 — 吸收自 solon-ai `McpServerParameters`（Claude Desktop 风格
 * `mcpServers: {name: {...}}`）与 soloncode `McpTypeResolver` 的别名归一。
 *
 * <p>配置源（缺省 `~/.free-harness/mcp.json`，数组形态）：</p>
 * <pre>{@code
 * [
 *   {"name":"fs","type":"stdio","command":"npx","args":["-y","@mcp/fs"],"env":{"HOME":"..."}},
 *   {"name":"search","type":"streamable","url":"https://mcp.example.com/mcp","enabled":true}
 * ]
 * }</pre>
 *
 * <p>type 别名归一（soloncode `McpTypeResolver` 语义）：
 * stdio/local → STDIO；sse/sse_http/sse-http → SSE；
 * streamable/http/remote → STREAMABLE；streamable_stateless → STREAMABLE（无状态标记保留）。</p>
 */
public record McpServerConfig(
    String name,
    Transport transport,
    /** STREAMABLE/SSE 用。 */
    String url,
    /** STDIO 用。 */
    String command,
    List<String> args,
    Map<String, String> env,
    Map<String, String> headers,
    boolean enabled
) {
    public enum Transport { STDIO, SSE, STREAMABLE }

    /** 从配置 Map 构建（JsonUtils.parseObject 后的形状；未知字段忽略）。 */
    @SuppressWarnings("unchecked")
    public static McpServerConfig fromMap(Map<String, Object> m) {
        String name = str(m, "name");
        if (name == null || name.isBlank()) throw new IllegalArgumentException("MCP server 配置缺 name");
        Transport t = normalize(str(m, "type"));
        return new McpServerConfig(
            name, t, str(m, "url"), str(m, "command"),
            m.get("args") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of(),
            m.get("env") instanceof Map<?, ?> e ? (Map<String, String>) e : Map.of(),
            m.get("headers") instanceof Map<?, ?> h ? (Map<String, String>) h : Map.of(),
            !Boolean.FALSE.equals(m.get("enabled")));
    }

    /** 别名归一（soloncode McpTypeResolver 语义）；缺省按有无 command/url 推断。 */
    public static Transport normalize(String type) {
        if (type == null || type.isBlank()) return Transport.STDIO;  // 有 command 才合理
        return switch (type.strip().toLowerCase()) {
            case "stdio", "local" -> Transport.STDIO;
            case "sse", "sse_http", "sse-http" -> Transport.SSE;
            case "streamable", "http", "remote", "streamable_stateless" -> Transport.STREAMABLE;
            default -> throw new IllegalArgumentException("未知 MCP 传输类型: " + type);
        };
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v != null ? String.valueOf(v) : null;
    }

    /** 序列化回配置 Map（mcp.json 持久化用；type 写规范名）。 */
    public Map<String, Object> toMap() {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("type", switch (transport) {
            case STDIO -> "stdio";
            case SSE -> "sse";
            case STREAMABLE -> "streamable";
        });
        if (url != null && !url.isBlank()) m.put("url", url);
        if (command != null && !command.isBlank()) m.put("command", command);
        if (!args.isEmpty()) m.put("args", args);
        if (!env.isEmpty()) m.put("env", env);
        if (!headers.isEmpty()) m.put("headers", headers);
        m.put("enabled", enabled);
        return m;
    }
}
