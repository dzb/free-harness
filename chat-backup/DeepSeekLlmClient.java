package com.jujin.agent.chat;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;

/**
 * DeepSeek LLM client implementation.
 *
 * <p>Supports function calling (tool use).
 */
public class DeepSeekLlmClient implements ChatAgent.LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(DeepSeekLlmClient.class);

    private static final String API_ENDPOINT = "https://api.deepseek.com/v1/chat/completions";
    private static final String DEFAULT_MODEL = "deepseek-chat";

    private final HttpClient httpClient;
    private final String apiKey;
    private final String model;

    public DeepSeekLlmClient(String apiKey) {
        this(apiKey, DEFAULT_MODEL);
    }

    public DeepSeekLlmClient(String apiKey, String model) {
        this.apiKey = apiKey;
        this.model = model;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    @Override
    public ChatAgent.LlmResponse chat(List<ConversationContext.Message> history, JsonArray tools) {
        try {
            // Build request
            var request = buildRequest(history, tools);

            // Call API
            var httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(API_ENDPOINT))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(request.toString()))
                .build();

            LOG.debug("Calling DeepSeek API with {} messages", history.size());

            var response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                LOG.error("DeepSeek API error: {} {}", response.statusCode(), response.body());
                return ChatAgent.LlmResponse.text("抱歉，AI服务暂时不可用");
            }

            // Parse response
            return parseResponse(response.body());

        } catch (Exception e) {
            LOG.error("LLM call failed", e);
            return ChatAgent.LlmResponse.text("抱歉，处理您的请求时出错了");
        }
    }

    private JsonObject buildRequest(List<ConversationContext.Message> history, JsonArray tools) {
        var request = new JsonObject();
        request.put("model", model);

        // Convert messages
        var messages = new JsonArray();
        for (var msg : history) {
            var jsonMsg = new JsonObject();
            jsonMsg.put("role", msg.role().name().toLowerCase());
            jsonMsg.put("content", msg.content());
            messages.add(jsonMsg);
        }
        request.put("messages", messages);

        // Add tools if available
        if (tools != null && tools.size() > 0) {
            request.put("tools", tools);
            request.put("tool_choice", "auto");
        }

        request.put("temperature", 0.7);
        request.put("max_tokens", 2000);

        return request;
    }

    private ChatAgent.LlmResponse parseResponse(String body) {
        try {
            var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(body);
            var choices = json.getArray("choices");
            if (choices == null || choices.isEmpty()) {
                return ChatAgent.LlmResponse.text("AI未返回有效响应");
            }

            var choice = choices.getObject(0);
            var message = choice.getObject("message");

            // Check for tool calls
            var toolCalls = message.getArray("tool_calls");
            if (toolCalls != null && !toolCalls.isEmpty()) {
                var calls = new ArrayList<ChatAgent.ToolCall>();
                for (int i = 0; i < toolCalls.size(); i++) {
                    var tc = toolCalls.getObject(i);
                    var function = tc.getObject("function");

                    var call = new ChatAgent.ToolCall(
                        tc.getString("id"),
                        function.getString("name"),
                        parseArguments(function.getString("arguments"))
                    );
                    calls.add(call);
                }
                return ChatAgent.LlmResponse.withTools(calls);
            }

            // Regular text response
            String content = message.getString("content");
            return ChatAgent.LlmResponse.text(content != null ? content : "");

        } catch (Exception e) {
            LOG.error("Failed to parse LLM response", e);
            return ChatAgent.LlmResponse.text("解析AI响应失败");
        }
    }

    private Map<String, Object> parseArguments(String argsJson) {
        try {
            var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(argsJson);
            var map = new HashMap<String, Object>();
            for (String key : json.keySet()) {
                map.put(key, json.get(key));
            }
            return map;
        } catch (Exception e) {
            LOG.error("Failed to parse tool arguments: {}", argsJson, e);
            return Map.of();
        }
    }
}
