package com.jujin.agent.analyst;

import com.jujin.agent.data.ConfigStore;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.annotation.Inject;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal LLM client for DeepSeek/OpenAI-compatible API.
 */
public class LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(LlmClient.class);
    private final String apiKey, baseUrl, backupUrl, model;
    private final int maxTokens;
    private final boolean thinking;
    private final HttpClient http;

    public LlmClient(String apiKey, String baseUrl, String model, int maxTokens) {
        this(apiKey, baseUrl, null, model, maxTokens, false);
    }

    public LlmClient(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens
    ) {
        this(apiKey, baseUrl, backupUrl, model, maxTokens, false);
    }

    LlmClient(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens, boolean thinking
    ) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.backupUrl = backupUrl;
        this.model = model;
        this.maxTokens = maxTokens;
        this.thinking = thinking;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        return call(buildBody(systemPrompt, userMessage));
    }

    public JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<Tool> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException {
        if (tools == null || tools.isEmpty()) return chatStructured(
            systemPrompt,
            userMessage
        );

        // Build messages list for multi-turn conversation
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.add(Map.of("role", "user", "content", userMessage));

        for (int round = 0; round < maxTurns; round++) {
            var body = buildBodyWithTools(messages, tools);
            var resp = callRaw(body);
            var toolCalls = extractToolCalls(resp);
            if (toolCalls.isEmpty()) {
                String content = resp.getString("content");
                if (content != null && !content.isBlank()) {
                    JsonObject r = parseJsonSafely(content);
                    if (!r.isEmpty()) return r;
                    return JsonUtils.parseObject(
                        "{\"reply\":" + JsonUtils.stringify(content) + "}"
                    );
                }
                break;
            }
            var asstMsg = new LinkedHashMap<String, Object>();
            asstMsg.put("role", "assistant");
            asstMsg.put("tool_calls", resp.raw().get("tool_calls"));
            messages.add(asstMsg);
            for (var tc : toolCalls) {
                String result;
                try {
                    result = executor.execute(tc.name(), tc.args());
                } catch (Exception e) {
                    result = "Error: " + e.getMessage();
                }
                messages.add(
                    Map.of(
                        "role",
                        "tool",
                        "tool_call_id",
                        tc.id(),
                        "content",
                        result != null ? result : ""
                    )
                );
            }
        }
        // Finalize: no response_format (incompatible with tool_calls)
        messages.add(
            Map.of(
                "role",
                "user",
                "content",
                "Now respond directly to the user. If you called tools, summarize the result. Keep it brief and in Chinese."
            )
        );
        var body = buildBodyFinal(messages);
        var resp = callRaw(body);
        String content = resp.getString("content");
        if (content == null) return JsonUtils.parseObject("{}");
        JsonObject r = parseJsonSafely(content);
        // Wrap plain-text responses (not JSON) in {"reply":"..."}
        if (r.isEmpty() && !content.isBlank()) {
            return JsonUtils.parseObject(
                "{\"reply\":" + JsonUtils.stringify(content) + "}"
            );
        }
        return r;
    }

    private JsonObject call(String body)
        throws IOException, InterruptedException {
        var resp = callRaw(body);
        String content = resp.getString("content");
        if (content == null || content.isBlank()) throw new IOException(
            "LLM returned empty content"
        );
        return parseJsonSafely(content);
    }

    private Message callRaw(String body)
        throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .timeout(Duration.ofSeconds(120))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IOException(
            "LLM API error " +
                resp.statusCode() +
                ": " +
                resp.body().substring(0, Math.min(500, resp.body().length()))
        );
        JsonObject json = JsonUtils.parseObject(resp.body());
        JsonArray choices = json != null ? json.getArray("choices") : null;
        if (choices == null || choices.isEmpty()) throw new IOException(
            "LLM returned empty choices"
        );
        JsonObject msg = choices.getObject(0).getObject("message");
        if (msg == null) throw new IOException("LLM response missing message");
        return new Message(msg);
    }

    private static JsonObject parseJsonSafely(String content) {
        if (content == null || content.isBlank()) return JsonUtils.parseObject(
            "{}"
        );
        String raw = content.strip();
        // Strip markdown code blocks
        if (raw.startsWith("```")) {
            int nl = raw.indexOf('\n');
            if (nl > 0) raw = raw.substring(nl);
            int end = raw.lastIndexOf("```");
            if (end > 0) raw = raw.substring(0, end);
            raw = raw.strip();
        }
        try {
            return JsonUtils.parseObject(raw);
        } catch (Exception e) {
            // LLM may have embedded unescaped control chars — sanitize and retry
            try {
                raw = sanitizeJsonStrings(raw);
                return JsonUtils.parseObject(raw);
            } catch (Exception e2) {
                LOG.warn(
                    "parseJsonSafely both attempts failed rawLen={} " +
                        "firstErr={} secondErr={} rawHead={} rawTail={}",
                    content.length(),
                    e.getMessage(),
                    e2.getMessage(),
                    content.substring(0, Math.min(500, content.length())),
                    content.substring(Math.max(0, content.length() - 200))
                );
                return JsonUtils.parseObject("{}");
            }
        }
    }

    private static String sanitizeJsonStrings(String json) {
        StringBuilder out = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && (i == 0 || json.charAt(i - 1) != '\\')) {
                if (inString) {
                    // Unescaped " inside a string — likely a content quote.
                    // Peek ahead: if next non-WS char is JSON structural, this closes the string;
                    // otherwise escape it as \"
                    int peek = i + 1;
                    while (
                            peek < json.length() &&
                            Character.isWhitespace(json.charAt(peek))
                        )
                        peek++;
                    if (peek < json.length()) {
                        char after = json.charAt(peek);
                        if (
                            after == ':' ||
                            after == ',' ||
                            after == '}' ||
                            after == ']'
                        ) {
                            inString = false;
                            out.append(c);
                        } else {
                            out.append("\\\"");
                        }
                    } else {
                        out.append("\\\"");
                    }
                } else {
                    inString = true;
                    out.append(c);
                }
            } else if (inString && c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                if (
                    next == '"' ||
                    next == '\\' ||
                    next == '/' ||
                    next == 'b' ||
                    next == 'f' ||
                    next == 'n' ||
                    next == 'r' ||
                    next == 't' ||
                    next == 'u'
                ) {
                    out.append('\\').append(next);
                } else {
                    out.append(next);
                }
                i++;
            } else if (inString && c < 0x20) {
                out.append(
                    c == '\n'
                        ? "\\n"
                        : c == '\r'
                          ? "\\r"
                          : c == '\t'
                            ? "\\t"
                            : ""
                );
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
    }

    private static List<ToolCall> extractToolCalls(Message msg) {
        var calls = new ArrayList<ToolCall>();
        JsonArray arr = msg.raw().getArray("tool_calls");
        if (arr == null) return calls;
        for (int i = 0; i < arr.size(); i++) {
            JsonObject tc = arr.getObject(i);
            if (tc == null) continue;
            String id = tc.getString("id");
            JsonObject fn = tc.getObject("function");
            if (fn == null) continue;
            String name = fn.getString("name");
            String argsStr = fn.getString("arguments");
            JsonObject args =
                argsStr != null
                    ? JsonUtils.parseObject(argsStr)
                    : JsonUtils.parseObject("{}");
            calls.add(new ToolCall(id, name, args));
        }
        return calls;
    }

    public record Tool(
        String name,
        String description,
        Map<String, Object> parameters
    ) {}

    public record ToolCall(String id, String name, JsonObject args) {}

    private String buildBody(String systemPrompt, String userMessage) {
        return buildBodyWithTools(
            List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userMessage)
            ),
            null
        );
    }

    /** Build final body: json_object is safe here (no tools in current request). */
    private String buildBodyFinal(List<Map<String, Object>> messages) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("response_format", Map.of("type", "json_object"));
        if (thinking) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", 0.3);
        }
        body.put("max_tokens", maxTokens);
        return JsonUtils.stringify(body);
    }

    private String buildBodyWithTools(
        List<Map<String, Object>> messages,
        List<Tool> tools
    ) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            var toolDefs = new ArrayList<Map<String, Object>>();
            for (var t : tools) {
                toolDefs.add(
                    Map.of(
                        "type",
                        "function",
                        "function",
                        Map.of(
                            "name",
                            t.name(),
                            "description",
                            t.description(),
                            "parameters",
                            t.parameters()
                        )
                    )
                );
            }
            body.put("tools", toolDefs);
        } else {
            body.put("response_format", Map.of("type", "json_object"));
        }
        if (thinking) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", 0.3);
        }
        body.put("max_tokens", maxTokens);
        try {
            return JsonUtils.stringify(body);
        } catch (RuntimeException e) {
            LOG.warn(
                "buildBody stringify failed model={} msgCount={} msg0Len={} error={}",
                model,
                messages.size(),
                !messages.isEmpty()
                    ? String.valueOf(messages.get(0).get("content")).length()
                    : 0,
                e.toString()
            );
            throw e;
        }
    }

    @FunctionalInterface
    public interface ToolExecutor {
        String execute(String toolName, JsonObject args);
    }

    @Override
    public String toString() {
        String masked =
            apiKey != null && apiKey.length() > 8
                ? apiKey.substring(0, 8) + "..."
                : "null";
        return "LlmClient{model='" + model + "', apiKey='" + masked + "'}";
    }

    /** Resolve API key: use non-empty @Value result, fall back to ConfigStore. */
    static String resolve(String value) {
        if (
            value != null && !value.isBlank() && !value.startsWith("${")
        ) return value;
        return ConfigStore.resolveApiKey();
    }

    /**
     * Register all LLM client implementations (fast, deep, thinking) with the IoC container.
     * Used by modules to avoid direct reference to package-private implementation classes.
     */
    public static void bindAll(Binder b) {
        b.bind(LlmClient.class).id("fast").to(FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(ThinkingLlmClient.class);
    }
}

    final class FastLlmClient extends LlmClient {

    @Inject
    FastLlmClient(
        @Value("${LLM_API_KEY:}") String apiKey,
        @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
        @Value("${LLM_FAST_MODEL:deepseek-v4-flash}") String model,
        @Value("${LLM_BACKUP_URL:}") String backupUrl
    ) {
        super(
            resolve(apiKey),
            !baseUrl.isBlank() ? baseUrl : "https://api.deepseek.com/v1",
            backupUrl,
            !model.isBlank() ? model : "deepseek-v4-flash",
            4096
        );
    }
}

    final class DeepLlmClient extends LlmClient {

    @Inject
    DeepLlmClient(
        @Value("${LLM_API_KEY:}") String apiKey,
        @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
        @Value("${LLM_DEEP_MODEL:deepseek-v4-pro}") String model,
        @Value("${LLM_BACKUP_URL:}") String backupUrl
    ) {
        super(
            resolve(apiKey),
            !baseUrl.isBlank() ? baseUrl : "https://api.deepseek.com/v1",
            backupUrl,
            !model.isBlank() ? model : "deepseek-v4-pro",
            8192
        );
    }
}

/** Thinking-mode client: deepseek-v4-pro + thinking param for complex decisions (PM). */
    final class ThinkingLlmClient extends LlmClient {

    @Inject
    ThinkingLlmClient(
        @Value("${LLM_API_KEY:}") String apiKey,
        @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
        @Value("${LLM_DEEP_MODEL:deepseek-v4-pro}") String model,
        @Value("${LLM_BACKUP_URL:}") String backupUrl
    ) {
        super(
            resolve(apiKey),
            !baseUrl.isBlank() ? baseUrl : "https://api.deepseek.com/v1",
            backupUrl,
            !model.isBlank() ? model : "deepseek-v4-pro",
            8192,
            true   // thinking mode enabled
        );
    }
}
