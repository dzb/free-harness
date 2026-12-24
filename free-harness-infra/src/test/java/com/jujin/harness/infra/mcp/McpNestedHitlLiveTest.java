package com.jujin.harness.infra.mcp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewGate;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.runner.TurnChat;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real stdio MCP >100-tool acceptance: config file -> subprocess protocol -> service ->
 * McpExternalAbility -> AgentRunner -> two-stage nested HITL approval.
 *
 * <p>Hermetic in the network sense (only a local Python server via stdio), but it starts a
 * subprocess, so it follows the repo rule: @Tag("live") + HARNESS_LIVE=1 gate. CI has a
 * dedicated step that enables just this class.</p>
 */
@Tag("live")
@EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class McpNestedHitlLiveTest {

    private static final String SERVER_PY = """
        import json, sys
        hits = sys.argv[1]
        tools = []
        for i in range(100):
            tools.append({"name": f"tool_{i}", "description": f"fixture tool {i}",
                          "inputSchema": {"type": "object",
                                          "properties": {"q": {"type": "string"}}}})
        tools.append({"name": "sensitive", "description": "explicit ASK target",
                      "inputSchema": {"type": "object",
                                      "properties": {"q": {"type": "string"}}}})

        def send(o):
            sys.stdout.write(json.dumps(o) + "\\n")
            sys.stdout.flush()

        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except Exception:
                continue
            m = msg.get("method")
            if m == "initialize":
                send({"jsonrpc": "2.0", "id": msg["id"], "result": {
                    "protocolVersion": "2024-11-05", "capabilities": {"tools": {}},
                    "serverInfo": {"name": "fixture", "version": "1"}}})
            elif m == "tools/list":
                send({"jsonrpc": "2.0", "id": msg["id"], "result": {"tools": tools}})
            elif m == "tools/call":
                p = msg.get("params") or {}
                name = p.get("name")
                args = p.get("arguments") or {}
                with open(hits, "a", encoding="utf-8") as f:
                    f.write(name + " " + json.dumps(args, ensure_ascii=False) + "\\n")
                send({"jsonrpc": "2.0", "id": msg["id"],
                      "result": {"content": [{"type": "text", "text": "executed " + str(name)}],
                                 "isError": False}})
            elif "id" in msg:
                send({"jsonrpc": "2.0", "id": msg["id"], "result": {}})
        """;

    private static final class ScriptedChat implements TurnChat {
        private final Deque<TurnReply> turns = new ArrayDeque<>();
        ScriptedChat add(TurnReply reply) { turns.add(reply); return this; }
        @Override public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools) {
            return turns.removeFirst();
        }
        @Override public JsonObject structured(String systemPrompt, String userMessage) {
            return JsonUtils.parseObject("{\"met\":false}");
        }
    }

    private static TurnChat.TurnReply call(String id, String q) {
        return new TurnChat.TurnReply(null, List.of(new TurnChat.ToolCall(id, "mcp_call_tool",
            JsonUtils.parseObject("{\"tool\":\"mcp_fixture_sensitive\",\"args\":{\"q\":\""
                + q + "\"}}"))), null);
    }

    private static TurnChat.TurnReply reply(String text) {
        return new TurnChat.TurnReply(text, List.of(), null);
    }

    @Test
    void realStdioHundredPlusToolsNestedApprovalAndRejection() throws Exception {
        var temp = Files.createTempDirectory("mcp-nested-e2e");
        var script = temp.resolve("server.py");
        var hits = temp.resolve("hits.log");
        Files.writeString(script, SERVER_PY, StandardCharsets.UTF_8);
        var server = new LinkedHashMap<String, Object>();
        server.put("command", "python3");
        server.put("args", List.of("-u", script.toString(), hits.toString()));
        var config = new LinkedHashMap<String, Object>();
        config.put("mcpServers", Map.of("fixture", server));
        var configFile = temp.resolve("mcp.json");
        Files.writeString(configFile, JsonUtils.toJson(config), StandardCharsets.UTF_8);

        var service = new McpToolsService(true, configFile.toString(), "", 200);
        try {
            // Wait for discovery. The service is intentionally given a real mcp.json.
            List<ToolDef> raw = service.tools();
            assertEquals(101, raw.size(), "real stdio server exposes 101 MCP tools");

            var runtime = new ToolRuntime(new PermissionEngine(List.of(
                PermissionEngine.Rule.of("ask-inner", "mcp_fixture_sensitive",
                    PermissionEngine.Decision.ASK, 10, "confirm sensitive MCP tool")),
                PermissionEngine.Decision.ALLOW));
            var ability = new McpExternalAbility(service, "ask", runtime);
            var registry = new AbilityRegistry(List.of(ability));
            var spec = AgentSpec.of("mcp-live-agent", "MCP live agent", List.of("mcp-external"),
                "run MCP tools", "use MCP tools");
            assertEquals(2, ability.tools(com.jujin.harness.agent.ability.Ability.Bindings.NONE).size(),
                ">100 tools are exposed only through search + call proxies");

            var chat = new ScriptedChat();
            chat.add(call("c1", "orig"));
            var runner = new AgentRunner(chat, runtime, registry,
                new ReviewGate((v, e, st) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(4));
            var opts = new AgentRunner.Options("preamble", null, true);

            var outer = assertThrows(AgentRunner.Suspended.class,
                () -> runner.run(spec, com.jujin.harness.agent.ability.Ability.Bindings.NONE, "任务", opts));
            assertEquals("mcp_call_tool", outer.toolName);
            assertFalse(Files.exists(hits), "outer suspension must not call the real server tool");

            var outerDecision = ApprovalDecision.approve(true).comment("outer note")
                .modifiedArgs(Map.of("args", Map.of("q", "edited")));
            var nested = assertThrows(AgentRunner.Suspended.class,
                () -> runner.resume(spec, com.jujin.harness.agent.ability.Ability.Bindings.NONE,
                    opts, outer, Map.of("c1", outerDecision)));
            assertEquals(1, nested.pendingApprovals.size());
            var card = nested.pendingApprovals.get(0);
            assertEquals("mcp_fixture_sensitive", card.toolName());
            assertTrue(card.callId().startsWith("c1#nested"), card.callId());
            assertEquals(0, Files.exists(hits) ? Files.readAllLines(hits).size() : 0,
                "inner ASK must wait for its own approval");

            chat.add(reply("MCP 调用完成"));
            var report = runner.resume(spec, com.jujin.harness.agent.ability.Ability.Bindings.NONE,
                opts, nested, Map.of(card.callId(), ApprovalDecision.approve()));
            assertEquals(AgentRunner.StopReason.ANSWERED, report.reason());
            assertEquals(1, Files.readAllLines(hits).size(), "approved inner tool executes exactly once");
            assertTrue(Files.readString(hits).contains("edited"), "outer modified args reach the real server");

            // Reject the outer proxy in a second run: the server must see no additional call.
            var chat2 = new ScriptedChat().add(call("c2", "deny"));
            chat2.add(reply("已取消 MCP 调用"));
            var runner2 = new AgentRunner(chat2, runtime, registry,
                new ReviewGate((v, e, st) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(4));
            var outer2 = assertThrows(AgentRunner.Suspended.class,
                () -> runner2.run(spec, com.jujin.harness.agent.ability.Ability.Bindings.NONE, "任务", opts));
            var denied = runner2.resume(spec, com.jujin.harness.agent.ability.Ability.Bindings.NONE,
                opts, outer2, Map.of("c2", ApprovalDecision.reject("no")));
            assertEquals(AgentRunner.StopReason.ANSWERED, denied.reason());
            assertEquals(1, Files.readAllLines(hits).size(), "rejected proxy must not call the server");
        } finally {
            service.close();
            Files.deleteIfExists(hits);
            Files.deleteIfExists(configFile);
            Files.deleteIfExists(script);
            Files.deleteIfExists(temp);
        }
    }
}
