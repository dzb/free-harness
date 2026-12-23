package com.jujin.harness.app.acp;

import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatMessage;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.agent.approval.ApprovalMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D1 补充契约（AcpProtocolTest/AcpEntrypointTest/ChatAgentAcpBridgeTest 之外）：
 * id 类型、notification 无回包、JSON-RPC 标准错误码、capability 错误、text 拼接、
 * 工具卡唯一/失败状态、close 解除映射、入口 stdout 纯净且不启 HTTP。
 */
class AcpPhaseD1Test {

    @TempDir
    Path dir;

    private ByteArrayOutputStream out;
    private FakePort port;
    private AcpServer server;

    static class FakePort implements AcpAgentPort {
        final AtomicReference<AcpPromptSink> sink = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<String> prompts = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> cwds = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> cancelled = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> closed = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile ChatAgent.ChatResponse response =
            new ChatAgent.ChatResponse.TextResponse("最终答案");
        volatile boolean block;
        int created;

        @Override public String newSession(String cwd) {
            cwds.add(cwd);
            return "chat-" + (++created);
        }

        @Override public ChatAgent.ChatResponse prompt(String chatSessionId, String text,
                                                       AcpPromptSink s) {
            prompts.add(text);
            sink.set(s);
            started.countDown();
            if (block) {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return response;
        }

        @Override public void cancel(String chatSessionId) {
            cancelled.add(chatSessionId);
            // 由测试在断言 cancel notification 无回包后显式 release，避免与结果输出竞态。
        }

        @Override public void close(String chatSessionId) {
            closed.add(chatSessionId);
            release.countDown();
        }
    }

    private void open(boolean block) {
        out = new ByteArrayOutputStream();
        port = new FakePort();
        port.block = block;
        server = new AcpServer(port, new AcpEventWriter(
            new PrintStream(out, true, StandardCharsets.UTF_8)));
    }

    private void init() {
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
    }

    private static String jsonString(String value) {
        return com.jujin.freeway.commons.json.JsonUtils.toJson(value);
    }

    private String newSession() {
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":" + jsonString(dir.toAbsolutePath().toString()) + "}}");
        return lastResult().getString("sessionId");
    }

    private List<com.jujin.freeway.commons.json.JsonObject> lines() {
        return out.toString(StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank())
            .map(AcpJsonRpc::parse).toList();
    }

    private com.jujin.freeway.commons.json.JsonObject last() {
        var l = lines();
        return l.get(l.size() - 1);
    }

    private com.jujin.freeway.commons.json.JsonObject lastResult() {
        return last().getObject("result");
    }

    private com.jujin.freeway.commons.json.JsonObject awaitResult(Object id) {
        long end = System.currentTimeMillis() + 4_000;
        while (System.currentTimeMillis() < end) {
            for (var l : lines()) {
                if (l.get("id") != null && String.valueOf(l.get("id")).equals(String.valueOf(id))
                        && l.get("result") != null) return l;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("等待结果超时 id=" + id + "\n" + out.toString(StandardCharsets.UTF_8));
        return null;
    }

    private static List<Map<String, Object>> chunks(ByteArrayOutputStream out) {
        return out.toString(StandardCharsets.UTF_8).lines().filter(l -> !l.isBlank())
            .map(AcpJsonRpc::parse)
            .filter(l -> "session/update".equals(l.getString("method")))
            .map(l -> l.getObject("params").getObject("update"))
            .filter(u -> u != null && "agent_message_chunk".equals(u.getString("sessionUpdate")))
            .map(com.jujin.freeway.commons.json.JsonObject::toMap)
            .toList();
    }

    // ── JSON-RPC ───────────────────────────────────────────────

    @Test
    void idsKeepTheirJsonTypeAndBlankLinesAreIgnored() {
        open(false);
        server.handleLine("");
        server.handleLine("   ");
        assertEquals(0, lines().size(), "空行不得产生输出");

        init();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"nope\"}");
        var number = lines().get(lines().size() - 1);
        assertTrue(number.get("id") instanceof Number, "数字 id 必须保持数字");
        assertEquals(42, ((Number) number.get("id")).intValue());

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"nope\"}");
        assertEquals("abc", lines().get(lines().size() - 1).getString("id"));
    }

    @Test
    void unknownNotificationMustNotProduceAResponse() {
        open(false);
        init();
        int before = lines().size();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"session/unknown\"}");
        assertEquals(before, lines().size(),
            "无 id 的未知 notification 不得回包（JSON-RPC 2.0）");
    }

    @Test
    void protocolErrorCodesFollowApprovedContract() {
        open(false);
        init();
        // 非法参数（缺 cwd）应为 -32602
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"session/new\","
            + "\"params\":{}}");
        assertEquals(-32602, last().getObject("error").getInt("code"),
            "invalid params 应使用 -32602，实际: " + out.toString(StandardCharsets.UTF_8));

        // 非 text block 应为 -32001 CAPABILITY_NOT_SUPPORTED
        String acpId = newSession();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"image\",\"data\":\"x\"}]}}");
        assertEquals(-32001, last().getObject("error").getInt("code"),
            "非 text block 应为 CAPABILITY_NOT_SUPPORTED(-32001)");

        // 未知会话应为 -32002 SESSION_NOT_FOUND
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"acp-missing\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"x\"}]}}");
        assertEquals(-32002, last().getObject("error").getInt("code"),
            "未知会话应为 SESSION_NOT_FOUND(-32002)");
    }

    @Test
    void invalidRequestMissingMethodUsesInvalidRequestCode() {
        open(false);
        init();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":6,\"params\":{}}");
        assertEquals(-32600, last().getObject("error").getInt("code"),
            "缺 method 的请求应为 Invalid Request(-32600)");
    }

    @Test
    void initializeCapabilitiesAreHonest() {
        open(false);
        init();
        var r = lastResult();
        assertEquals(1, r.getInt("protocolVersion"));
        var caps = r.getObject("agentCapabilities");
        var prompt = caps.getObject("promptCapabilities");
        assertFalse(prompt.getBoolean("image"));
        assertFalse(prompt.getBoolean("audio"));
        assertFalse(prompt.getBoolean("embeddedContext"));
        var mcp = caps.getObject("mcpCapabilities");
        assertNotSame(Boolean.TRUE, mcp.get("http"), "不得广告 MCP http");
        assertNotSame(Boolean.TRUE, mcp.get("sse"), "不得广告 MCP sse");
        assertTrue(caps.getObject("sessionCapabilities").getObject("close") != null);
        assertNull(caps.getObject("sessionCapabilities").getObject("load"),
            "不得广告 load");
        assertEquals("free-harness", r.getObject("agentInfo").getString("name"));
        assertEquals(0, r.getArray("authMethods").toList().size());
    }

    @Test
    void methodsBeforeInitializeAreRejected() {
        open(false);
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":" + jsonString(dir.toAbsolutePath().toString()) + "}}");
        assertEquals(-32003, last().getObject("error").getInt("code"));
    }

    // ── session / prompt ───────────────────────────────────────

    @Test
    void sessionNewValidatesCwdAndKeepsMapping() {
        open(false);
        init();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":\"relative\"}}");
        assertEquals(AcpProtocol.INVALID_PARAMS, last().getObject("error").getInt("code"));
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":" + jsonString(dir.resolve("nope").toString()) + "}}");
        assertEquals(AcpProtocol.INVALID_PARAMS, last().getObject("error").getInt("code"));

        String a = newSession();
        String b = newSession();
        assertTrue(a.startsWith("acp-") && b.startsWith("acp-"));
        assertNotEquals(a, b);
        assertEquals(2, port.created);
        assertEquals(dir.toAbsolutePath().toString(), port.cwds.get(0));
    }

    @Test
    void promptConcatenatesTextBlocksAndDoesNotDuplicateFinalText() {
        open(false);
        port.response = new ChatAgent.ChatResponse.TextResponse("甲乙");
        port.sink.set(null);
        // 通过 server 的实时 sink 发 delta：fake port 在 prompt 里主动推两段
        port = new FakePort() {
            @Override public ChatAgent.ChatResponse prompt(String chatSid, String text,
                                                           AcpPromptSink s) {
                prompts.add(text);
                s.onDelta("甲");
                s.onDelta("乙");
                return new ChatAgent.ChatResponse.TextResponse("甲乙");
            }
        };
        out = new ByteArrayOutputStream();
        server = new AcpServer(port, new AcpEventWriter(
            new PrintStream(out, true, StandardCharsets.UTF_8)));
        init();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"你\"},{\"type\":\"text\",\"text\":\"好\"}]}}");
        var res = awaitResult(10);
        assertEquals("end_turn", res.getObject("result").getString("stopReason"));
        assertEquals("你好", port.prompts.get(0), "text blocks 必须按序拼接");
        var texts = chunks(out).stream().map(m -> String.valueOf(m.get("content")))
            .toList();
        assertEquals(2, texts.size(), "有 delta 时不得补发最终全文: " + texts);
        assertTrue(texts.get(0).contains("甲") && texts.get(1).contains("乙"));
    }

    @Test
    void finalTextIsSentOnceWhenNoDeltas() {
        open(false);
        init();
        String acpId = newSession();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"hi\"}]}}");
        awaitResult(11);
        assertEquals(1, chunks(out).size());
        assertTrue(String.valueOf(chunks(out).get(0).get("content")).contains("最终答案"));
    }

    @Test
    void toolCallsAreCompletedFailedWithUniqueIds() {
        open(false);
        port = new FakePort() {
            @Override public ChatAgent.ChatResponse prompt(String chatSid, String text,
                                                           AcpPromptSink s) {
                s.onToolUse(new AgentRunner.ToolUse("get_quote", "{\"code\":\"600519\"}",
                    "ok", 12, AgentRunner.ToolUse.Status.OK));
                s.onToolUse(new AgentRunner.ToolUse("backfill_data", "{}",
                    "denied", 3, AgentRunner.ToolUse.Status.FAILED));
                return new ChatAgent.ChatResponse.TextResponse("done");
            }
        };
        out = new ByteArrayOutputStream();
        server = new AcpServer(port, new AcpEventWriter(
            new PrintStream(out, true, StandardCharsets.UTF_8)));
        init();
        String acpId = newSession();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"x\"}]}}");
        awaitResult(12);

        var calls = out.toString(StandardCharsets.UTF_8).lines()
            .map(AcpJsonRpc::parse)
            .filter(l -> "session/update".equals(l.getString("method")))
            .map(l -> l.getObject("params").getObject("update"))
            .filter(u -> "tool_call".equals(u.getString("sessionUpdate")))
            .toList();
        assertEquals(2, calls.size());
        assertEquals("completed", calls.get(0).getString("status"));
        assertEquals("failed", calls.get(1).getString("status"));
        assertNotEquals(calls.get(0).getString("toolCallId"), calls.get(1).getString("toolCallId"));
        assertTrue(calls.get(0).getString("toolCallId").startsWith("tool-"));
    }

    @Test
    void busyCancelUnknownSessionAndClose() throws Exception {
        open(true);
        init();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"慢\"}]}}");
        assertTrue(port.started.await(3, TimeUnit.SECONDS));

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"并发\"}]}}");
        assertEquals(AcpProtocol.CONCURRENT_PROMPT, last().getObject("error").getInt("code"));

        int beforeCancel = lines().size();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"session/cancel\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\"}}");
        assertEquals(beforeCancel, lines().size(), "cancel 是 notification，不得回包");
        assertEquals("chat-1", port.cancelled.get(0));
        port.response = new ChatAgent.ChatResponse.ErrorResponse("", "cancelled");
        port.release.countDown();
        var cancelled = awaitResult(13);
        assertEquals("cancelled", cancelled.getObject("result").getString("stopReason"));

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"session/close\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\"}}");
        assertNotNull(last().getObject("result"));
        assertEquals(List.of("chat-1"), port.closed);
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":16,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"after\"}]}}");
        assertEquals(AcpProtocol.UNKNOWN_SESSION, last().getObject("error").getInt("code"));

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"session/close\","
            + "\"params\":{\"sessionId\":\"acp-missing\"}}");
        assertNotNull(last().getObject("error"));
    }

    @Test
    void nonTextBlocksAllRejectedWithoutCallingPrompt() {
        open(false);
        init();
        String acpId = newSession();
        for (String type : List.of("image", "audio", "resource", "embeddedContext")) {
            server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"session/prompt\","
                + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
                + "{\"type\":\"" + type + "\"}]}}");
            assertNotNull(last().getObject("error"), type);
        }
        assertTrue(port.prompts.isEmpty(), "非 text block 不得调用后端 prompt");
    }

    // ── Bridge ─────────────────────────────────────────────────

    private static ChatAgent agent(ChatSessionStore sessions) {
        return new ChatAgent(null, null, null, null, sessions, null, null, null,
            null, null, null, null, null, new com.jujin.harness.app.goal.GoalStore(),
            null, false, null, null);
    }

    @Test
    void bridgeSetsReadonlyCancelAndCloseKeepsHistory() {
        var sessions = new ChatSessionStore(false);
        var chat = agent(sessions);
        var bridge = new ChatAgentAcpBridge(chat);
        String sid = bridge.newSession("/tmp");

        assertEquals(ApprovalMode.READONLY, chat.approvalMode(sid));
        sessions.addMessageWithResult(sid, ChatMessage.user("你好"));
        assertDoesNotThrow(() -> bridge.cancel(sid));
        assertDoesNotThrow(() -> bridge.close(sid));
        assertEquals("local", chat.sessionOwner(sid), "close 不删会话");
        assertEquals(1, sessions.getMessages(sid).size(), "close 不清历史");
        assertDoesNotThrow(() -> bridge.close(sid));
    }

    // ── 入口：stdout 纯净、不启 HTTP、EOF 关容器 ─────────────────

    private static final List<String> MANAGED = List.of(
        "harness.data.dir", "harness.home", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

    @Test
    void acpEntryWritesOnlyProtocolToStdoutAndDoesNotStartHttp(@TempDir Path sandbox) throws Exception {
        var previous = new LinkedHashMap<String, String>();
        for (String key : MANAGED) previous.put(key, System.getProperty(key));
        var oldIn = System.in;
        var oldOut = System.out;
        var oldErr = System.err;
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        try {
            System.setProperty("harness.data.dir", sandbox.resolve("app").toString());
            System.setProperty("harness.home", sandbox.resolve("data").toString());
            System.setProperty("harness.config.dir", sandbox.resolve("config").toString());
            System.setProperty("harness.runtime.dir", sandbox.resolve("runtime").toString());
            System.setProperty("harness.log.dir", sandbox.resolve("logs").toString());
            System.setProperty("freeway.db.url",
                "jdbc:sqlite:" + sandbox.resolve("market.db") + "?busy_timeout=10000");
            System.setProperty("freeway.db.username", "sa");
            System.setProperty("freeway.db.password", "");
            System.setProperty("freeway.data.firstboot.skip", "true");
            System.setProperty("freeway.data.warmup.skip", "true");
            System.setProperty("freeway.data.catchup.skip", "true");
            System.setProperty("freeway.data.universe.autoseed", "false");
            System.setProperty("freeway.scheduler.daily.skip", "true");
            System.setProperty("LLM_API_KEY", "sk-test");
            Files.createDirectories(sandbox.resolve("workspace"));
            // 避免 DataModule 启动时因空股票索引缓存触发外网抓取（保持 hermetic）。
            var cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
            Files.createDirectories(cacheDir);
            Files.writeString(cacheDir.resolve("stocks.jsonl"),
                "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                    + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");

            String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"session/new\",\"params\":{"
                + "\"cwd\":" + jsonString(sandbox.resolve("workspace").toAbsolutePath().toString())
                + "}}\n";
            System.setIn(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));

            AcpMain.run(new String[]{});

            var lines = stdout.toString(StandardCharsets.UTF_8).lines()
                .filter(l -> !l.isBlank()).toList();
            assertEquals(2, lines.size(), "stdout 只能有两条协议响应\n" + lines + "\nERR:"
                + stderr.toString(StandardCharsets.UTF_8));
            for (String line : lines) {
                var parsed = AcpJsonRpc.parse(line);
                assertEquals("2.0", parsed.getString("jsonrpc"), "stdout 混入非协议内容: " + line);
            }
            assertTrue(AcpJsonRpc.parse(lines.get(0)).getObject("result")
                .getObject("agentCapabilities") != null);
            assertTrue(AcpJsonRpc.parse(lines.get(1)).getObject("result")
                .getString("sessionId").startsWith("acp-"));

            Path portFile = sandbox.resolve("data").resolve("runtime").resolve("http.port");
            assertFalse(Files.exists(portFile), "acp 入口不得启动 HTTP/写端口文件");
        } finally {
            System.setIn(oldIn);
            System.setOut(oldOut);
            System.setErr(oldErr);
            for (var e : previous.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
