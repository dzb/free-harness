package com.jujin.agent.analysis;

import com.jujin.agent.data.ConfigStore;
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

/**
 * Minimal LLM client for DeepSeek/OpenAI-compatible API.
 */
public class LlmClient {

    private final String apiKey, baseUrl, backupUrl, model;
    private final HttpClient http;

    public LlmClient(String apiKey, String baseUrl, String model) {
        this(apiKey, baseUrl, null, model);
    }

    public LlmClient(String apiKey, String baseUrl, String backupUrl, String model) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.backupUrl = backupUrl;
        this.model = model;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30)).build();
    }

    public JsonObject chatStructured(String systemPrompt, String userMessage) throws IOException, InterruptedException {
        return call(buildBody(systemPrompt, userMessage));
    }

    public JsonObject chatWithTools(String systemPrompt, String userMessage,
                                     List<Tool> tools, ToolExecutor executor, int maxTurns) throws IOException, InterruptedException {
        if (tools == null || tools.isEmpty())
            return chatStructured(systemPrompt, userMessage);
        return call(buildBody(systemPrompt, userMessage));
    }

    private String buildBody(String systemPrompt, String userMessage) {
        var messages = new LinkedHashMap<String, Object>();
        var sys = new LinkedHashMap<String, Object>();
        sys.put("role", "system"); sys.put("content", systemPrompt);
        var usr = new LinkedHashMap<String, Object>();
        usr.put("role", "user"); usr.put("content", userMessage);
        messages.put("model", model);
        messages.put("messages", List.of(sys, usr));
        messages.put("response_format", Map.of("type", "json_object"));
        return JsonUtils.stringify(messages);
    }

    private JsonObject call(String body) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new IOException("LLM API error " + resp.statusCode() + ": " + resp.body());
        JsonObject json = JsonUtils.parseObject(resp.body());
        JsonArray choices = json != null ? json.getArray("choices") : null;
        if (choices == null || choices.isEmpty())
            throw new IOException("LLM returned empty choices");
        JsonObject message = choices.getObject(0).getObject("message");
        if (message == null) throw new IOException("LLM response missing message");
        String content = message.getString("content");
        if (content == null || content.isBlank())
            throw new IOException("LLM returned empty content");
        content = content.strip();
        if (content.startsWith("```")) {
            int nl = content.indexOf('\n');
            if (nl > 0) content = content.substring(nl);
            int end = content.lastIndexOf("```");
            if (end > 0) content = content.substring(0, end);
            content = content.strip();
        }
        JsonObject r = JsonUtils.parseObject(content);
        if (r == null)
            throw new IOException("LLM response not JSON: " + content.substring(0, Math.min(100, content.length())));
        return r;
    }

    public record Tool(String name, String description, Map<String, Object> parameters) {}
    public record ToolCall(String id, String type, String function) {}

    @FunctionalInterface
    public interface ToolExecutor {
        String execute(String toolName, JsonObject args);
    }

    @Override public String toString() {
        String masked = apiKey != null && apiKey.length() > 8
            ? apiKey.substring(0, 8) + "..." : "null";
        return "LlmClient{model='" + model + "', apiKey='" + masked + "'}";
    }

    /** Resolve API key: use non-empty @Value result, fall back to ConfigStore. */
    static String resolve(String value) {
        if (value != null && !value.isBlank() && !value.startsWith("${"))
            return value;
        return ConfigStore.resolveApiKey();
    }
}

final class FastLlmClient extends LlmClient {
    FastLlmClient(@Value("${LLM_API_KEY:}") String apiKey,
                  @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
                  @Value("${LLM_BACKUP_URL:}") String backupUrl,
                  @Value("${LLM_FAST_MODEL:deepseek-v4-flash}") String model) {
        super(resolve(apiKey), baseUrl, backupUrl, model);
    }
    FastLlmClient(String apiKey) {
        this(apiKey, "https://api.deepseek.com/v1", "", "deepseek-v4-flash");
    }
}

final class DeepLlmClient extends LlmClient {
    DeepLlmClient(@Value("${LLM_API_KEY:}") String apiKey,
                  @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
                  @Value("${LLM_BACKUP_URL:}") String backupUrl,
                  @Value("${LLM_DEEP_MODEL:deepseek-v4-pro}") String model) {
        super(resolve(apiKey), baseUrl, backupUrl, model);
    }
    DeepLlmClient(String apiKey) {
        this(apiKey, "https://api.deepseek.com/v1", "", "deepseek-v4-pro");
    }
}
