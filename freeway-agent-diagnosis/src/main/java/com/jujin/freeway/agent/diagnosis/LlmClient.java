package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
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
 * Supports system prompt + user message + structured JSON output.
 */
public final class LlmClient {

    private final String apiKey, baseUrl, model;
    private final HttpClient http;

    public LlmClient(String apiKey, String baseUrl, String model) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.model = model;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    /** Send a prompt and extract JSON from the structured response. */
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        String raw = chatRaw(
            systemPrompt,
            userMessage,
            "json_object"
        ).getString("content");
        if (raw == null) return JsonUtils.parseObject("{}");
        // Extract JSON from markdown code block if present
        if (raw.contains("```json")) {
            raw = raw.substring(raw.indexOf("```json") + 7);
            if (raw.contains("```")) raw = raw.substring(0, raw.indexOf("```"));
        }
        return JsonUtils.parseObject(raw.trim());
    }

    private Message chatRaw(String system, String user, String responseFormat)
        throws IOException, InterruptedException {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (system != null && !system.isBlank()) {
            messages.add(Map.of("role", "system", "content", system));
        }
        messages.add(Map.of("role", "user", "content", user));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("temperature", 0.3);
        body.put("max_tokens", 4096);
        if (responseFormat != null) {
            body.put("response_format", Map.of("type", responseFormat));
        }

        var req = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "chat/completions"))
            .timeout(Duration.ofSeconds(120))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(JsonUtils.stringify(body))
            )
            .build();

        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException(
                "LLM API error " +
                    resp.statusCode() +
                    ": " +
                    resp
                        .body()
                        .substring(0, Math.min(500, resp.body().length()))
            );
        }
        JsonObject root = JsonUtils.parseObject(resp.body());
        JsonArray choices = root.getArray("choices");
        return new Message(choices.getObject(0).getObject("message"));
    }

    private record Message(JsonObject raw) {
        String getString(String key) {
            return raw != null ? raw.getString(key) : null;
        }
    }
}
