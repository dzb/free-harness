package com.jujin.harness.infra.mcp;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.ToolDef;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import org.junit.jupiter.api.Tag;

/**
 * MCP 端点实跑 — 起一个真实 stdio 子进程 MCP server（python 脚本），
 * 走完「连接 → listTools → schema 透传 → callTool」全链。
 *
 * <p>无 python3 的环境跳过（不 mock：假 server 也要真协议）。</p>
 */
@Tag("live")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class McpStdioLiveTest {

    private static final String SERVER_PY = """
        import json, sys
        def send(o):
            sys.stdout.write(json.dumps(o) + "\\n"); sys.stdout.flush()
        for line in sys.stdin:
            line = line.strip()
            if not line: continue
            try: msg = json.loads(line)
            except Exception: continue
            m = msg.get("method")
            if m == "initialize":
                send({"jsonrpc":"2.0","id":msg["id"],"result":{"protocolVersion":"2024-11-05",
                  "capabilities":{"tools":{}},"serverInfo":{"name":"e2e","version":"1"}}})
            elif m == "tools/list":
                send({"jsonrpc":"2.0","id":msg["id"],"result":{"tools":[
                  {"name":"echo","description":"Echo back the text","inputSchema":{"type":"object",
                   "properties":{"text":{"type":"string","description":"text to echo"}},"required":["text"]}},
                  {"name":"add","description":"Add two numbers","inputSchema":{"type":"object",
                   "properties":{"a":{"type":"number"},"b":{"type":"number"}},"required":["a","b"]}}
                ]}})
            elif m == "tools/call":
                p = msg["params"]; n = p["name"]; a = p.get("arguments") or {}
                if n == "echo": txt = a.get("text","")
                elif n == "add": txt = str(a.get("a",0)+a.get("b",0))
                else: txt = "?"
                send({"jsonrpc":"2.0","id":msg["id"],
                  "result":{"content":[{"type":"text","text":txt}],"isError":False}})
            elif "id" in msg:
                send({"jsonrpc":"2.0","id":msg["id"],"result":{}})
        """;

    private static boolean pythonAvailable() {
        try {
            var p = new ProcessBuilder("python3", "--version").redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) { return false; }
    }

    @Test
    void stdioServerDiscoveryAndCall() throws Exception {
        assumeTrue(pythonAvailable(), "环境无 python3，跳过 stdio 实跑");
        Path dir = Files.createTempDirectory("mcp-e2e");
        Path script = dir.resolve("server.py");
        Files.writeString(script, SERVER_PY, StandardCharsets.UTF_8);

        var cfg = new McpServerConfig("fixture", McpServerConfig.Transport.STDIO, null,
            "python3", List.of("-u", script.toString()), Map.of(), Map.of(), true);
        var provider = new McpClientProvider(cfg);
        try {
            // 懒连接：tools() 之前不应有连接
            assertFalse(provider.isConnected(), "构造后不应立即连接");

            List<ToolDef> tools = provider.tools();
            assertEquals(2, tools.size(), "应发现 echo/add 两个工具");
            assertTrue(provider.isConnected(), "tools() 后应已连接");

            var echo = tools.stream().filter(t -> t.name().endsWith("_echo")).findFirst().orElseThrow();
            // 现名已规范化为 mcp_fixture_echo
            assertEquals("mcp_fixture_echo", echo.name());
            // schema 透传：原始 description 必须还在
            assertTrue(echo.inputSchema().contains("text to echo"), "schema 描述须透传");
            assertTrue(echo.inputSchema().contains("\"required\""));
            // Map 形态可用（进 LLM 请求体）
            Map<String, Object> schemaMap = echo.inputSchemaMap();
            assertEquals("object", schemaMap.get("type"));
            assertTrue(schemaMap.containsKey("properties"));

            // 真实调用
            String out = provider.callTool("echo", Map.of("text", "你好 MCP"));
            assertEquals("你好 MCP", out);

            var add = tools.stream().filter(t -> t.name().endsWith("_add")).findFirst().orElseThrow();
            assertEquals("5", add.execute(JsonUtils.parseObject("{\"a\":2,\"b\":3}")),
                "ToolDef.execute 应走 callTool 闭包");
        } finally {
            provider.close();
        }
    }
}
