package com.jujin.harness.app.acp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.app.chat.ChatAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACP v1：initialize/new/prompt/cancel/close 与错误码、stdout 纯净。 */
class AcpProtocolTest {

    @TempDir
    Path dir;

    private ByteArrayOutputStream out;
    private AcpServer server;

    static class FakePort implements AcpAgentPort {
        final AtomicReference<AcpPromptSink> sink = new AtomicReference<>();
        final CountDownLatch promptStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile ChatAgent.ChatResponse response = new ChatAgent.ChatResponse.TextResponse("最终答案");
        volatile boolean cancelled;
        volatile boolean closed;
        int created;

        @Override public String newSession(String cwd) { created++; return "chat-" + created; }

        @Override public ChatAgent.ChatResponse prompt(String chatSessionId, String text,
                                                       AcpPromptSink s) {
            sink.set(s);
            promptStarted.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return response;
        }

        @Override public void cancel(String chatSessionId) {
            cancelled = true;
            release.countDown();
        }

        @Override public void close(String chatSessionId) { closed = true; release.countDown(); }
    }

    private FakePort port = new FakePort();

    private void open() {
        out = new ByteArrayOutputStream();
        server = new AcpServer(port, new AcpEventWriter(
            new PrintStream(out, true, StandardCharsets.UTF_8)));
    }

    private void initialize() {
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
    }

    private static String jsonString(String value) {
        return com.jujin.freeway.commons.json.JsonUtils.toJson(value);
    }

    private String newSession() {
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":" + jsonString(dir.toAbsolutePath().toString()) + "}}");
        return lastResult().getString("sessionId");
    }

    private List<JsonObject> lines() {
        return out.toString(StandardCharsets.UTF_8).lines()
            .filter(l -> !l.isBlank()).map(AcpJsonRpc::parse).toList();
    }

    private JsonObject last() { return lines().get(lines().size() - 1); }

    private JsonObject lastResult() { return last().getObject("result"); }

    private JsonObject awaitResult(Object id) {
        long end = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < end) {
            for (var l : lines()) {
                if (l.get("id") != null && String.valueOf(l.get("id")).equals(String.valueOf(id))
                        && l.get("result") != null) return l;
            }
            try { Thread.sleep(10); } catch (InterruptedException e) { break; }
        }
        throw new AssertionError("未等到结果 id=" + id + "\n" + out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void initializeAdvertisesReadOnlyCapabilities() {
        open();
        initialize();

        var result = lastResult();
        assertEquals(1, result.getInt("protocolVersion"));
        var caps = result.getObject("agentCapabilities");
        var prompt = caps.getObject("promptCapabilities");
        assertFalse(prompt.getBoolean("image"));
        assertFalse(prompt.getBoolean("audio"));
        assertFalse(prompt.getBoolean("embeddedContext"));
        assertTrue(caps.getObject("sessionCapabilities").getObject("close") != null);
        assertFalse(caps.getObject("mcpCapabilities").getBoolean("stdio"));
        assertEquals("free-harness", result.getObject("agentInfo").getString("name"));
        assertEquals(0, result.getArray("authMethods").toList().size());
    }

    @Test
    void methodsBeforeInitializeAreRejected() {
        open();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":\"/tmp\"}}");
        assertEquals(AcpProtocol.NOT_INITIALIZED,
            last().getObject("error").getInt("code"));
    }

    @Test
    void invalidJsonUnknownMethodAndUnsupportedAreCoded() {
        open();
        server.handleLine("{not json");
        assertEquals(AcpProtocol.PARSE_ERROR, last().getObject("error").getInt("code"));

        initialize();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"session/load\"}");
        assertEquals(AcpProtocol.METHOD_NOT_FOUND, last().getObject("error").getInt("code"));
    }

    @Test
    void newSessionRequiresExistingAbsoluteCwd() {
        open();
        initialize();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":\"relative\"}}");
        assertEquals(AcpProtocol.INVALID_PARAMS, last().getObject("error").getInt("code"));
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"session/new\","
            + "\"params\":{\"cwd\":" + jsonString(dir.resolve("missing").toString()) + "}}");
        assertEquals(AcpProtocol.INVALID_PARAMS, last().getObject("error").getInt("code"));

        String acpId = newSession();
        assertTrue(acpId.startsWith("acp-"), acpId);
        assertEquals(1, port.created);
    }

    @Test
    void promptStreamsFinalTextOnceWithoutDeltas() {
        open();
        initialize();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"你好\"}]}}");
        port.release.countDown();

        var response = awaitResult(10);
        assertEquals("end_turn", response.getObject("result").getString("stopReason"));
        var chunks = lines().stream().filter(l -> "session/update".equals(l.getString("method"))
                && l.getObject("params").getObject("update") != null
                && "agent_message_chunk".equals(
                    l.getObject("params").getObject("update").getString("sessionUpdate")))
            .toList();
        assertEquals(1, chunks.size(), "无 delta 时只补发一次最终文本");
        assertEquals("最终答案", chunks.get(0).getObject("params").getObject("update")
            .getObject("content").getString("text"));
    }

    @Test
    void deltaStreamIsNotDuplicatedByFinalText() throws Exception {
        open();
        var deltaPort = new FakePort() {
            @Override public ChatAgent.ChatResponse prompt(String chatSessionId, String text,
                                                           AcpPromptSink s) {
                s.onDelta("甲");
                s.onDelta("乙");
                return new ChatAgent.ChatResponse.TextResponse("甲乙");
            }
        };
        port = deltaPort;
        open();
        initialize();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"hi\"}]}}");
        awaitResult(11);

        var texts = lines().stream().filter(l -> "session/update".equals(l.getString("method")))
            .map(l -> l.getObject("params").getObject("update"))
            .filter(u -> "agent_message_chunk".equals(u.getString("sessionUpdate")))
            .map(u -> u.getObject("content").getString("text")).toList();
        assertEquals(List.of("甲", "乙"), texts, "有 delta 时不得重复最终文本");
    }

    @Test
    void toolUseBecomesCompletedToolCall() throws Exception {
        open();
        var toolPort = new FakePort() {
            @Override public ChatAgent.ChatResponse prompt(String chatSessionId, String text,
                                                           AcpPromptSink s) {
                s.onToolUse(new AgentRunner.ToolUse("get_quote", "{\"code\":\"600519\"}",
                    "贵州茅台", 12, AgentRunner.ToolUse.Status.OK));
                return new ChatAgent.ChatResponse.TextResponse("done");
            }
        };
        port = toolPort;
        open();
        initialize();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"查茅台\"}]}}");
        awaitResult(12);

        var call = lines().stream().filter(l -> "session/update".equals(l.getString("method")))
            .map(l -> l.getObject("params").getObject("update"))
            .filter(u -> "tool_call".equals(u.getString("sessionUpdate")))
            .findFirst().orElseThrow();
        assertEquals("get_quote", call.getString("title"));
        assertEquals("other", call.getString("kind"));
        assertEquals("completed", call.getString("status"));
        assertTrue(call.getString("toolCallId").startsWith("tool-"));
    }

    @Test
    void nonTextBlockRejectedAndConcurrentPromptIsBusy() throws Exception {
        open();
        initialize();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"image\",\"data\":\"x\"}]}}");
        assertEquals(AcpProtocol.CAPABILITY_NOT_SUPPORTED,
            last().getObject("error").getInt("code"));

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"慢\"}]}}");
        assertTrue(port.promptStarted.await(3, TimeUnit.SECONDS));
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"并发\"}]}}");
        assertEquals(AcpProtocol.CONCURRENT_PROMPT, last().getObject("error").getInt("code"));
        port.release.countDown();
        awaitResult(14);
    }

    @Test
    void cancelMarksPromptCancelled() {
        open();
        initialize();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":16,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"长任务\"}]}}");
        server.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"session/cancel\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\"}}");

        var response = awaitResult(16);
        assertEquals("cancelled", response.getObject("result").getString("stopReason"));
        assertTrue(port.cancelled);
    }

    @Test
    void closeRemovesMappingAndUnknownSessionIsCoded() {
        open();
        initialize();
        String acpId = newSession();
        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"session/close\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\"}}");
        assertTrue(port.closed);
        assertEquals(0, server.registry().size());

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":18,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"x\"}]}}");
        assertEquals(AcpProtocol.UNKNOWN_SESSION, last().getObject("error").getInt("code"));
    }

    @Test
    void stdoutContainsOnlyJsonRpcLines() {
        open();
        initialize();
        newSession();

        String raw = out.toString(StandardCharsets.UTF_8);
        for (String line : raw.lines().filter(l -> !l.isBlank()).toList()) {
            var parsed = AcpJsonRpc.parse(line);
            assertEquals("2.0", parsed.getString("jsonrpc"), line);
        }
    }

    @Test
    void approvalResponseIsRejectedAsUnsupported() {
        open();
        var approvalPort = new FakePort() {
            @Override public ChatAgent.ChatResponse prompt(String chatSessionId, String text,
                                                           AcpPromptSink s) {
                return new ChatAgent.ChatResponse.ApprovalResponse("等待审批", chatSessionId,
                    "batch-1", List.of(), "call-1", "backfill_data", "{}");
            }
        };
        port = approvalPort;
        open();
        initialize();
        String acpId = newSession();

        server.handleLine("{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"session/prompt\","
            + "\"params\":{\"sessionId\":\"" + acpId + "\",\"prompt\":["
            + "{\"type\":\"text\",\"text\":\"写数据\"}]}}");

        var response = awaitResultOrError(20);
        assertEquals(AcpProtocol.CAPABILITY_NOT_SUPPORTED,
            response.getObject("error").getInt("code"));
        assertTrue(response.getObject("error").getString("message")
            .contains("CAPABILITY_NOT_SUPPORTED"));
    }

    private JsonObject awaitResultOrError(Object id) {
        long end = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < end) {
            for (var l : lines()) {
                if (l.get("id") != null && String.valueOf(l.get("id")).equals(String.valueOf(id))
                        && (l.get("result") != null || l.get("error") != null)) return l;
            }
            try { Thread.sleep(10); } catch (InterruptedException e) { break; }
        }
        throw new AssertionError("未等到响应 id=" + id);
    }
}
