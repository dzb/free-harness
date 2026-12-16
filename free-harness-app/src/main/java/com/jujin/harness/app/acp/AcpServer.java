package com.jujin.harness.app.acp;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.app.chat.ChatAgent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ACP v1 只读 stdio 宿主：initialize / session-new/prompt/cancel/close。
 *
 * <p>不支持 load/resume/list/permission/图片/音频/embedded/MCP/configOptions；
 * 错误码见 {@link AcpProtocol}。stdout 只由 {@link AcpEventWriter} 写入。
 */
final class AcpServer {

    private final AcpAgentPort port;
    private final AcpSessionRegistry sessions = new AcpSessionRegistry();
    private final AcpEventWriter writer;
    private final AtomicInteger toolSeq = new AtomicInteger();
    private volatile boolean initialized;

    AcpServer(AcpAgentPort port, AcpEventWriter writer) {
        this.port = port;
        this.writer = writer;
    }

    AcpSessionRegistry registry() { return sessions; }

    /** 处理一行 stdin；空行忽略，非法 JSON 返回 -32700。 */
    void handleLine(String line) {
        if (line == null || line.isBlank()) return;
        JsonObject req;
        try {
            req = AcpJsonRpc.parse(line);
            if (req == null) throw new IllegalArgumentException("empty document");
        } catch (RuntimeException e) {
            writer.error(null, AcpProtocol.PARSE_ERROR, "Invalid JSON: " + e.getMessage());
            return;
        }
        Object id = req.get("id");
        String method = req.getString("method");
        if (method == null) {
            if (id != null) writer.error(id, AcpProtocol.INVALID_REQUEST, "缺少 method");
            return;
        }
        JsonObject params = req.getObject("params");
        if (!AcpProtocol.METHOD_INITIALIZE.equals(method) && !initialized) {
            if (id != null) writer.error(id, AcpProtocol.NOT_INITIALIZED, "尚未 initialize");
            return;
        }
        switch (method) {
            case AcpProtocol.METHOD_INITIALIZE -> initialize(id);
            case AcpProtocol.METHOD_SESSION_NEW -> newSession(id, params);
            case AcpProtocol.METHOD_SESSION_PROMPT -> prompt(id, params);
            case AcpProtocol.METHOD_SESSION_CANCEL -> cancel(params);
            case AcpProtocol.METHOD_SESSION_CLOSE -> close(id, params);
            default -> {
                // JSON-RPC notification（无 id）不得回包；未知 notification 静默忽略。
                if (id != null) writer.error(id, AcpProtocol.METHOD_NOT_FOUND,
                    "不支持的方法: " + method);
            }
        }
    }

    private void initialize(Object id) {
        initialized = true;
        var promptCaps = new LinkedHashMap<String, Object>();
        promptCaps.put("image", false);
        promptCaps.put("audio", false);
        promptCaps.put("embeddedContext", false);
        var sessionCaps = new LinkedHashMap<String, Object>();
        sessionCaps.put("close", Map.of());
        var caps = new LinkedHashMap<String, Object>();
        caps.put("promptCapabilities", promptCaps);
        caps.put("sessionCapabilities", sessionCaps);
        caps.put("mcpCapabilities", Map.of("stdio", false, "http", false));
        var agentInfo = new LinkedHashMap<String, Object>();
        agentInfo.put("name", "free-harness");
        agentInfo.put("version", com.jujin.harness.app.BuildInfo.current().version());
        var result = new LinkedHashMap<String, Object>();
        result.put("protocolVersion", AcpProtocol.VERSION);
        result.put("agentCapabilities", caps);
        result.put("authMethods", List.of());
        result.put("agentInfo", agentInfo);
        writer.result(id, result);
    }

    private void newSession(Object id, JsonObject params) {
        String cwd = params == null ? null : params.getString("cwd");
        if (cwd == null || cwd.isBlank()) {
            writer.error(id, AcpProtocol.INVALID_PARAMS, "cwd 必填");
            return;
        }
        Path dir;
        try {
            dir = Path.of(cwd);
        } catch (RuntimeException e) {
            writer.error(id, AcpProtocol.INVALID_PARAMS, "cwd 非法: " + cwd);
            return;
        }
        if (!dir.isAbsolute() || !Files.isDirectory(dir)) {
            writer.error(id, AcpProtocol.INVALID_PARAMS, "cwd 必须是存在的绝对目录: " + cwd);
            return;
        }
        String cwdValue = dir.toString();
        try {
            // 解析真实路径做可读性/符号链接校验；cwd 目前不参与工具执行，metadata 保留原值。
            dir.toRealPath();
        } catch (Exception e) {
            writer.error(id, AcpProtocol.INVALID_PARAMS, "cwd 不可读: " + cwd);
            return;
        }
        String chatSid;
        try {
            chatSid = port.newSession(cwdValue);
        } catch (RuntimeException e) {
            writer.error(id, AcpProtocol.INVALID_PARAMS, "创建会话失败: " + e.getMessage());
            return;
        }
        String acpId = "acp-" + UUID.randomUUID();
        sessions.put(new AcpSessionRegistry.Session(acpId, chatSid, cwdValue));
        writer.result(id, Map.of("sessionId", acpId));
    }

    private void prompt(Object id, JsonObject params) {
        String acpId = params == null ? null : params.getString("sessionId");
        var session = sessions.get(acpId);
        if (session == null) {
            writer.error(id, AcpProtocol.UNKNOWN_SESSION, "未知会话: " + acpId);
            return;
        }
        if (!session.busy.compareAndSet(false, true)) {
            writer.error(id, AcpProtocol.CONCURRENT_PROMPT, "该会话已有进行中的 prompt");
            return;
        }
        String text;
        try {
            text = extractText(params);
        } catch (UnsupportedPromptBlockException e) {
            session.busy.set(false);
            writer.error(id, AcpProtocol.CAPABILITY_NOT_SUPPORTED, e.getMessage());
            return;
        } catch (IllegalArgumentException e) {
            session.busy.set(false);
            writer.error(id, AcpProtocol.INVALID_PARAMS, e.getMessage());
            return;
        }
        session.cancelled.set(false);   // 受理时重置；cancel 可早于执行线程到达
        Thread thread = Thread.ofVirtual().name("acp-prompt-" + acpId).unstarted(
            () -> runPrompt(id, session, text));
        session.activePrompt = thread;
        thread.start();
    }

    /** 只接受 text block；image/audio/embedded 等按 CAPABILITY_NOT_SUPPORTED 拒绝。 */
    static String extractText(JsonObject params) {
        var prompt = params == null ? null : params.getArray("prompt");
        if (prompt == null || prompt.toList().isEmpty()) {
            throw new IllegalArgumentException("prompt 不能为空");
        }
        var sb = new StringBuilder();
        for (Object o : prompt.toList()) {
            if (!(o instanceof java.util.Map<?, ?> block)) {
                throw new IllegalArgumentException("prompt block 必须是对象");
            }
            Object type = block.get("type");
            if (!"text".equals(String.valueOf(type))) {
                throw new UnsupportedPromptBlockException("只支持 text block: " + type);
            }
            Object text = block.get("text");
            if (!(text instanceof String t)) {
                throw new IllegalArgumentException("text block 缺 text");
            }
            sb.append(t);
        }
        if (sb.isEmpty()) throw new IllegalArgumentException("prompt 不能为空");
        return sb.toString();
    }

    private void runPrompt(Object id, AcpSessionRegistry.Session session, String text) {
        var streamed = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            if (session.closed || session.cancelled.get()) {
                result(id, Map.of("stopReason", "cancelled"));
                return;
            }
            var response = port.prompt(session.chatSessionId, text,
                new AcpPromptSink() {
                    @Override public void onDelta(String delta) {
                        if (delta == null || delta.isEmpty()) return;
                        streamed.set(true);
                        chunk(session, delta);
                    }
                    @Override public void onToolUse(AgentRunner.ToolUse use) {
                        toolCall(session, use);
                    }
                }, session.cancelled::get);
            if (session.closed || session.cancelled.get()) {
                result(id, Map.of("stopReason", "cancelled"));
                return;
            }
            if (response instanceof ChatAgent.ChatResponse.BusyResponse busy) {
                error(id, AcpProtocol.CONCURRENT_PROMPT, busy.text());
                return;
            }
            if (response instanceof ChatAgent.ChatResponse.ApprovalResponse) {
                // READONLY 下不应出现；出现即说明能力越界，明确拒绝而不是挂起。
                error(id, AcpProtocol.CAPABILITY_NOT_SUPPORTED,
                    "CAPABILITY_NOT_SUPPORTED: ACP 只读宿主不接审批");
                return;
            }
            boolean cancelled = session.cancelled.get()
                || response instanceof ChatAgent.ChatResponse.ErrorResponse er
                    && er.condition() != null && "cancelled".equals(er.condition());
            if (response instanceof ChatAgent.ChatResponse.ErrorResponse er) {
                if (!er.text().isBlank()) chunk(session, er.text());
                result(id, Map.of("stopReason", cancelled ? "cancelled" : "refusal"));
                return;
            }
            if (!streamed.get()) {
                String finalText = response == null ? "" : response.text();
                if (finalText != null && !finalText.isEmpty()) chunk(session, finalText);
            }
            result(id, Map.of("stopReason", cancelled ? "cancelled" : "end_turn"));
        } catch (RuntimeException e) {
            if (!session.closed) {
                error(id, AcpProtocol.INTERNAL_ERROR,
                    "prompt 执行失败: " + (e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage()));
            }
        } finally {
            session.busy.set(false);
            if (session.activePrompt == Thread.currentThread()) session.activePrompt = null;
        }
    }

    private void cancel(JsonObject params) {
        String acpId = params == null ? null : params.getString("sessionId");
        var session = sessions.get(acpId);
        if (session == null) return;   // notification：未知会话静默
        session.cancelled.set(true);
        try {
            port.cancel(session.chatSessionId);
        } catch (RuntimeException ignored) {
            // cancel 是尽力而为
        }
    }

    private void close(Object id, JsonObject params) {
        String acpId = params == null ? null : params.getString("sessionId");
        var session = sessions.get(acpId);
        if (session != null) {
            session.closed = true;
            session.cancelled.set(true);
        }
        session = sessions.remove(acpId);
        if (session == null) {
            error(id, AcpProtocol.UNKNOWN_SESSION, "未知会话: " + acpId);
            return;
        }
        try {
            port.close(session.chatSessionId);
        } catch (RuntimeException ignored) {
            // close 不因后端异常失败
        }
        joinActive(session);
        result(id, Map.of());
    }

    /** EOF/容器关闭：终止所有会话，结算在途 prompt。 */
    void closeAll() {
        for (String acpId : new ArrayList<>(sessions.ids())) {
            var session = sessions.remove(acpId);
            if (session == null) continue;
            session.closed = true;
            session.cancelled.set(true);
            try {
                port.close(session.chatSessionId);
            } catch (RuntimeException ignored) {
                // 关闭尽力而为
            }
            joinActive(session);
        }
    }

    private static void joinActive(AcpSessionRegistry.Session session) {
        Thread t = session.activePrompt;
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void result(Object id, Object result) {
        if (id != null) writer.result(id, result);
    }

    private void error(Object id, int code, String message) {
        if (id != null) writer.error(id, code, message);
    }

    private void chunk(AcpSessionRegistry.Session session, String text) {
        if (session.closed) return;
        var update = new LinkedHashMap<String, Object>();
        update.put("sessionUpdate", "agent_message_chunk");
        update.put("content", Map.of("type", "text", "text", text));
        writer.notify("session/update", Map.of("sessionId", session.acpId, "update", update));
    }

    private void toolCall(AcpSessionRegistry.Session session, AgentRunner.ToolUse use) {
        if (session.closed) return;
        var update = new LinkedHashMap<String, Object>();
        update.put("sessionUpdate", "tool_call");
        update.put("toolCallId", "tool-" + toolSeq.incrementAndGet());
        update.put("title", use.tool());
        update.put("kind", "other");
        update.put("status", use.status() == AgentRunner.ToolUse.Status.OK
            || use.status() == AgentRunner.ToolUse.Status.EMPTY ? "completed" : "failed");
        update.put("rawInput", Map.of("summary", safe(use.argsSummary())));
        update.put("rawOutput", Map.of("summary", safe(use.resultSummary())));
        writer.notify("session/update", Map.of("sessionId", session.acpId, "update", update));
    }

    private static String safe(String s) { return s == null ? "" : s; }

    /** prompt 中出现未声明支持的 block 类型。 */
    private static final class UnsupportedPromptBlockException extends IllegalArgumentException {
        UnsupportedPromptBlockException(String message) { super(message); }
    }
}
