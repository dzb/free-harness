package com.jujin.harness.infra.mcp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** MCP 集成离线单测 — 配置归一、schema 透传、未配置 provider 的降级行为。 */
class McpIntegrationTest {

    // ── 配置归一（McpTypeResolver 语义）─────────────────────

    @Test
    void transportAliasesNormalize() {
        assertEquals(McpServerConfig.Transport.STDIO, McpServerConfig.normalize("stdio"));
        assertEquals(McpServerConfig.Transport.STDIO, McpServerConfig.normalize("local"));
        assertEquals(McpServerConfig.Transport.SSE, McpServerConfig.normalize("sse"));
        assertEquals(McpServerConfig.Transport.SSE, McpServerConfig.normalize("SSE-HTTP"));
        assertEquals(McpServerConfig.Transport.STREAMABLE, McpServerConfig.normalize("streamable"));
        assertEquals(McpServerConfig.Transport.STREAMABLE, McpServerConfig.normalize("http"));
        assertEquals(McpServerConfig.Transport.STREAMABLE, McpServerConfig.normalize("remote"));
        assertEquals(McpServerConfig.Transport.STREAMABLE, McpServerConfig.normalize("streamable_stateless"));
    }

    @Test
    void unknownTransportRejected() {
        assertThrows(IllegalArgumentException.class, () -> McpServerConfig.normalize("carrier-pigeon"));
    }

    @Test
    void fromMapParsesClaudeDesktopStyle() {
        var cfg = McpServerConfig.fromMap(Map.of(
            "name", "fs",
            "command", "npx",
            "args", List.of("-y", "@mcp/fs"),
            "env", Map.of("HOME", System.getProperty("java.io.tmpdir")),
            "enabled", true));
        assertEquals("fs", cfg.name());
        assertEquals(McpServerConfig.Transport.STDIO, cfg.transport());
        assertEquals("npx", cfg.command());
        assertEquals(List.of("-y", "@mcp/fs"), cfg.args());
        assertTrue(cfg.enabled());
    }

    @Test
    void fromMapStreamableWithUrl() {
        var cfg = McpServerConfig.fromMap(Map.of(
            "name", "search",
            "type", "streamable",
            "url", "https://mcp.example.com/mcp"));
        assertEquals(McpServerConfig.Transport.STREAMABLE, cfg.transport());
        assertEquals("https://mcp.example.com/mcp", cfg.url());
    }

    @Test
    void missingNameRejected() {
        assertThrows(IllegalArgumentException.class, () -> McpServerConfig.fromMap(Map.of("command", "x")));
    }

    @Test
    void disabledServerExplicit() {
        var cfg = McpServerConfig.fromMap(Map.of("name", "off", "command", "x", "enabled", false));
        assertFalse(cfg.enabled());
    }

    // ── schema 透传（solon-ai FunctionToolDesc 决策）─────────

    @Test
    void jsonSchemaToStringPassthrough() throws Exception {
        // JsonSchema record 是 SDK 解析产物——本测试用 ToolDef.fromRawSchema 验证透传路径
        var def = ToolDef.fromRawSchema("mcp_fs_read_file", "读文件",
            "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\",\"description\":\"文件路径\"}},\"required\":[\"path\"]}",
            false, args -> "ok");
        assertEquals("mcp_fs_read_file", def.name());
        String schema = def.inputSchema();
        assertTrue(schema.contains("\"path\""), "透传 schema 须保留原属性");
        assertTrue(schema.contains("文件路径"), "透传 schema 须保留原描述");
        assertFalse(def.readOnly());
        assertEquals("ok", def.execute(null));
    }

    @Test
    void rawSchemaRejectsInvalidJson() {
        assertThrows(IllegalArgumentException.class, () -> ToolDef.fromRawSchema(
            "mcp_bad", "desc", "not-json{", false, args -> "ok"));
        assertThrows(IllegalArgumentException.class, () -> ToolDef.fromRawSchema(
            "mcp_bad", "desc", "[1,2,3]", false, args -> "ok"));  // 数组不是 object
    }

    @Test
    void emptyRawSchemaDefaultsToObject() throws Exception {
        var def = ToolDef.fromRawSchema("mcp_noargs", "无参工具", "", true, args -> "ok");
        assertTrue(def.inputSchema().contains("\"object\""));
        assertTrue(def.readOnly());
    }

    @Test
    void mcpToolNamePrefixEnforced() {
        // mcp_<server>_<tool> 拼接必须过 ToolDef 名字规范
        var def = ToolDef.fromRawSchema("mcp_fs_read_file", "", null, true, args -> "ok");
        assertTrue(def.name().startsWith("mcp_"));
        // 服务器名含大写/非法字符会拼出非法工具名 → fromRawSchema 拒绝（防注入工具名）
        assertThrows(IllegalArgumentException.class, () -> ToolDef.fromRawSchema(
            "mcp_BadServer_read", "", null, true, args -> "ok"));
    }

    // ── 未配置 provider 的降级 ───────────────────────────────

    @Test
    void disabledProviderReturnsNoTools() {
        var cfg = McpServerConfig.fromMap(Map.of("name", "off", "command", "x", "enabled", false));
        var provider = new McpClientProvider(cfg);
        assertTrue(provider.tools().isEmpty(), "disabled server 不得尝试连接");
        assertFalse(provider.isConnected());
        // callTool 未连接 → 抛 IllegalStateException（不是静默空）
        assertThrows(IllegalStateException.class,
            () -> provider.callTool("any", Map.of()));
    }

    /** JsonObject → Map（fromMap 输入约定）。 */
    private static Map<String, Object> jsonObjectToMap(JsonObject o) {
        var m = new java.util.LinkedHashMap<String, Object>();
        for (String k : o.keySet()) m.put(k, o.get(k));
        return m;
    }

    // ── 配置文件解析（mcp.json 数组形态）────────────────────

    @Test
    void mcpJsonArrayParses() throws Exception {
        var arr = JsonUtils.parseObject("""
            {"servers":[
              {"name":"fs","command":"npx"},
              {"name":"search","type":"streamable","url":"https://mcp.example.com/mcp"}
            ]}""");
        var servers = arr.getArray("servers");
        assertEquals(2, servers.size());
        var c1 = McpServerConfig.fromMap(jsonObjectToMap(servers.getObject(0)));
        var c2 = McpServerConfig.fromMap(jsonObjectToMap(servers.getObject(1)));
        assertEquals(McpServerConfig.Transport.STDIO, c1.transport());
        assertEquals(McpServerConfig.Transport.STREAMABLE, c2.transport());
    }

}
