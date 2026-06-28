package com.jujin.agent.analysis;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Value;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal LLM client for DeepSeek/OpenAI-compatible API.
 * Supports system prompt + user message + structured JSON output + function calling.
 */
public class LlmClient {

    private final String apiKey, baseUrl, backupUrl, model;
    private final HttpClient http;

    public LlmClient(String apiKey, String baseUrl, String model) {
        this(apiKey, baseUrl, null, model);
    }

    public LlmClient(@Value("${LLM_API_KEY:${DEEPSEEK_API_KEY:}}") String apiKey,
                     @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
                     @Value("${LLM_BACKUP_URL:}") String backupUrl,
                     String model) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.backupUrl = backupUrl != null && !backupUrl.isBlank()
            ? (backupUrl.endsWith("/") ? backupUrl : backupUrl + "/") : null;
        this.model = model;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    /** A tool definition for function calling (OpenAI-compatible schema). */
    public record Tool(String name, String description, Map<String, Object> parameters) {}

    /** A tool call returned by the LLM. */
    public record ToolCall(String id, String name, JsonObject arguments) {}

    /** Executes a tool call and returns the result string. */
    @FunctionalInterface
    public interface ToolExecutor {
        String execute(String toolName, JsonObject arguments) throws Exception;
    }

    /** Send a prompt and extract JSON from the structured response. */
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        String raw = chatRaw(systemPrompt, userMessage, "json_object", null)
            .getString("content");
        return parseJson(raw);
    }

    // ═══════════════════════════════════════════════════════════════
    // Function Calling
    // ═══════════════════════════════════════════════════════════════

    /**
     * Chat with function calling support. The LLM may call tools to gather
     * additional data before producing a final JSON response.
     *
     * @param systemPrompt  system message
     * @param userMessage   initial user message
     * @param tools         available tools
     * @param executor      executes tool calls, returning result string
     * @param maxRounds     maximum tool-call rounds (1-3)
     * @return final structured JsonObject
     */
    public JsonObject chatWithTools(String systemPrompt, String userMessage,
                                     List<Tool> tools, ToolExecutor executor,
                                     int maxRounds)
        throws IOException, InterruptedException {
        // Build messages list for multi-turn conversation
        List<Map<String, Object>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        messages.add(Map.of("role", "user", "content", userMessage));

        for (int round = 0; round < maxRounds; round++) {
            var body = buildBody(messages, "json_object", tools);
            var msg = sendRequest(body);
            var toolCalls = extractToolCalls(msg);

            if (toolCalls.isEmpty()) {
                // No more tool calls — extract final JSON
                String content = msg.getString("content");
                if (content != null && !content.isBlank()) {
                    return parseJson(content);
                }
                // Fallback: content may be null if last tool call produced final answer
                return JsonUtils.parseObject("{}");
            }

            // Execute all tool calls
            messages.add(toMessage(msg));
            for (var tc : toolCalls) {
                String result;
                try {
                    result = executor.execute(tc.name(), tc.arguments());
                } catch (Exception e) {
                    result = "Error: " + e.getMessage();
                }
                messages.add(Map.of(
                    "role", "tool",
                    "tool_call_id", tc.id(),
                    "content", result != null ? result : ""
                ));
            }
        }
        // Max rounds reached — remove tools and ask LLM to finalize
        var body = buildBody(messages, "json_object", null);
        var msg = sendRequest(body);
        String content = msg.getString("content");
        if (content == null || content.isBlank()) {
            // LLM may have produced empty response; try once more without json_object
            messages.add(Map.of("role", "user", "content",
                "Provide your final conclusion as valid JSON."));
            body = buildBody(messages, null, null);
            msg = sendRequest(body);
            content = msg.getString("content");
        }
        return parseJson(content != null ? content : "{}");
    }

    // ═══════════════════════════════════════════════════════════════
    // Internal
    // ═══════════════════════════════════════════════════════════════

    private Message chatRaw(String system, String user, String responseFormat,
                             List<Tool> tools)
        throws IOException, InterruptedException {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (system != null && !system.isBlank()) {
            messages.add(Map.of("role", "system", "content", system));
        }
        messages.add(Map.of("role", "user", "content", user));
        return sendRequest(buildBody(messages, responseFormat, tools));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildBody(List<Map<String, Object>> messages,
                                           String responseFormat, List<Tool> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("temperature", 0.3);
        body.put("max_tokens", 4096);
        if (responseFormat != null && tools == null) {
            body.put("response_format", Map.of("type", responseFormat));
        }
        if (tools != null && !tools.isEmpty()) {
            List<Map<String, Object>> toolDefs = new ArrayList<>();
            for (var t : tools) {
                toolDefs.add(Map.of(
                    "type", "function",
                    "function", Map.of(
                        "name", t.name(),
                        "description", t.description(),
                        "parameters", t.parameters()
                    )
                ));
            }
            body.put("tools", toolDefs);
        }
        return body;
    }

    private Message sendRequest(Map<String, Object> body)
        throws IOException, InterruptedException {
        IOException primaryError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String url = (attempt == 0 || backupUrl == null)
                ? baseUrl : backupUrl;
            if (attempt > 0) {
                body.put("model", model); // ensure model is set for backup
            }
            try {
                var req = HttpRequest.newBuilder()
                    .uri(URI.create(url + "chat/completions"))
                    .timeout(Duration.ofSeconds(120))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.stringify(body)))
                    .build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    throw new IOException("LLM API error " + resp.statusCode() + ": " +
                        resp.body().substring(0, Math.min(300, resp.body().length())));
                }
                JsonObject root = JsonUtils.parseObject(resp.body());
                JsonArray choices = root.getArray("choices");
                return new Message(choices.getObject(0).getObject("message"));
            } catch (IOException e) {
                primaryError = e;
                if (attempt == 0 && backupUrl != null) {
                    try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                }
            }
        }
        throw primaryError != null ? primaryError : new IOException("LLM API error");
    }

    /** Extract tool calls from an assistant message. */
    private static List<ToolCall> extractToolCalls(Message msg) {
        List<ToolCall> calls = new ArrayList<>();
        JsonArray arr = msg.asObject().getArray("tool_calls");
        if (arr == null) return calls;
        for (int i = 0; i < arr.size(); i++) {
            JsonObject tc = arr.getObject(i);
            if (tc == null) continue;
            String id = tc.getString("id");
            JsonObject fn = tc.getObject("function");
            if (fn == null) continue;
            String name = fn.getString("name");
            String args = fn.getString("arguments");
            JsonObject argsObj = args != null ? JsonUtils.parseObject(args) : JsonUtils.parseObject("{}");
            calls.add(new ToolCall(id, name, argsObj));
        }
        return calls;
    }

    /** Convert a Message to the format expected in the messages list. */
    private static Map<String, Object> toMessage(Message msg) {
        return Map.of("role", "assistant", "tool_calls", msg.asObject().get("tool_calls"));
    }

    /** Parse JSON from LLM output, with aggressive sanitization for malformed responses. */
    private static JsonObject parseJson(String raw) {
        if (raw == null || raw.isBlank()) return JsonUtils.parseObject("{}");
        // Strip markdown code fences
        if (raw.contains("```json")) {
            raw = raw.substring(raw.indexOf("```json") + 7);
            if (raw.contains("```")) raw = raw.substring(0, raw.indexOf("```"));
        } else if (raw.contains("```")) {
            raw = raw.substring(raw.indexOf("```") + 3);
            if (raw.contains("```")) raw = raw.substring(0, raw.indexOf("```"));
        }
        raw = raw.trim();
        // Extract just the JSON object: find first '{' and matching '}'
        int start = raw.indexOf('{');
        if (start < 0) return JsonUtils.parseObject("{}");
        int depth = 0, end = -1;
        boolean inStr = false;
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '"' && (i == 0 || raw.charAt(i - 1) != '\\')) inStr = !inStr;
            if (!inStr) {
                if (c == '{') depth++;
                else if (c == '}') { depth--; if (depth == 0) { end = i + 1; break; } }
            }
        }
        if (end > start) raw = raw.substring(start, end);
        else raw = raw.substring(start); // fallback: take everything after first {

        // Try to parse, with escalating sanitization
        try {
            return JsonUtils.parseObject(raw);
        } catch (Exception e1) {
            try {
                String cleaned = sanitizeJsonStrings(raw);
                return JsonUtils.parseObject(cleaned);
            } catch (Exception e2) {
                // Last resort: treat as free text, wrap in JSON
                String escaped = raw.replace("\\", "\\\\").replace("\"", "\\\"")
                    .replace("\n", "\\n").replace("\r", "");
                return JsonUtils.parseObject("{\"content\":\"" + escaped + "\"}");
            }
        }
    }

    private static String sanitizeJsonStrings(String json) {
        StringBuilder out = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && (i == 0 || json.charAt(i - 1) != '\\')) {
                inString = !inString;
                out.append(c);
            } else if (inString && c < 0x20) {
                out.append("\\n");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private record Message(JsonObject raw) {
        String getString(String key) {
            return raw != null ? raw.getString(key) : null;
        }
        JsonObject asObject() { return raw; }
    }
}

// ── Named variants for IoC ─────────────────────────────────

/**
 * Fast model variant — auto-constructed by IoC with @Value injection.
 */
final class FastLlmClient extends LlmClient {
    FastLlmClient(@Value("${LLM_API_KEY:${DEEPSEEK_API_KEY:}}") String apiKey,
                  @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
                  @Value("${LLM_BACKUP_URL:}") String backupUrl,
                  @Value("${LLM_FAST_MODEL:deepseek-v4-flash}") String model) {
        super(apiKey, baseUrl, backupUrl, model);
    }
}

final class DeepLlmClient extends LlmClient {
    DeepLlmClient(@Value("${LLM_API_KEY:${DEEPSEEK_API_KEY:}}") String apiKey,
                  @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
                  @Value("${LLM_BACKUP_URL:}") String backupUrl,
                  @Value("${LLM_DEEP_MODEL:deepseek-v4-pro}") String model) {
        super(apiKey, baseUrl, backupUrl, model);
    }
}
