package com.jujin.agent.chat;

import com.jujin.agent.analysis.AnalyseGraph;
import com.jujin.agent.data.LocalDataStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Main chat agent - orchestrates conversation with LLM and tools.
 *
 * <p>Flow:
 * <pre>
 * 1. Receive user message
 * 2. Get/create conversation context
 * 3. Resolve pronouns
 * 4. Classify intent (optional clarification)
 * 5. Add to history
 * 6. Call LLM with tools
 * 7. Process tool calls
 * 8. Return response
 * </pre>
 */
public class ChatAgent {

    private static final Logger LOG = LoggerFactory.getLogger(ChatAgent.class);

    private final ContextManager contextManager;
    private final ToolRegistry toolRegistry;
    private final LlmClient llmClient;

    public ChatAgent(AnalyseGraph analyseGraph,
                     LocalDataStore dataStore,
                     LlmClient llmClient) {
        this.contextManager = new ContextManager();
        this.llmClient = llmClient;

        // Register tools
        this.toolRegistry = new ToolRegistry();
        var tools = new AgentToolsImpl(
            analyseGraph,
            dataStore,
            new SimpleWatchlistService()
        );
        toolRegistry.register(tools);

        LOG.info("ChatAgent initialized with {} tools", toolRegistry.getAll().size());
    }

    /**
     * Process a chat message.
     *
     * @param sessionId session identifier
     * @param message user message
     * @return agent response
     */
    public String chat(String sessionId, String message) {
        try {
            // 1. Get context
            var context = contextManager.getOrCreate(sessionId);
            LOG.debug("Processing message for session {}", sessionId);

            // 2. Resolve pronouns
            String resolvedMessage = message;
            if (PronounResolver.containsPronouns(message)) {
                resolvedMessage = PronounResolver.resolve(message, context);
                LOG.debug("Resolved pronouns: {} -> {}", message, resolvedMessage);
            }

            // 3. Classify intent
            var classification = IntentClassifier.classify(resolvedMessage);
            LOG.debug("Intent: {}, confidence: {}",
                classification.intent(), classification.confidence());

            // 4. Check if clarification needed
            if (classification.needsClarification()) {
                String clarification = IntentClassifier.generateClarification(classification);
                if (clarification != null) {
                    // Add to history
                    context.addMessage(new ConversationContext.Message(
                        ConversationContext.Message.Role.USER, message));
                    context.addMessage(new ConversationContext.Message(
                        ConversationContext.Message.Role.ASSISTANT, clarification));
                    return clarification;
                }
            }

            // 5. Add user message to history
            context.addMessage(new ConversationContext.Message(
                ConversationContext.Message.Role.USER, resolvedMessage));

            // 6. Build LLM request
            var history = context.getHistory(10); // Last 10 messages
            var tools = toolRegistry.toOpenAIFormat();

            // 7. Call LLM
            var response = llmClient.chat(history, tools);

            // 8. Process tool calls (if any)
            int maxIterations = 5;
            int iteration = 0;
            while (response.hasToolCalls() && iteration++ < maxIterations) {
                LOG.debug("Processing {} tool calls (iteration {})",
                    response.toolCalls().size(), iteration);

                for (var toolCall : response.toolCalls()) {
                    String toolResult = invokeToolSafely(toolCall);

                    // Add tool result to history
                    var toolMsg = new ConversationContext.Message(
                        ConversationContext.Message.Role.TOOL,
                        toolResult
                    );
                    context.addMessage(toolMsg);
                }

                // Continue conversation with tool results
                var updatedHistory = context.getHistory(10);
                response = llmClient.chat(updatedHistory, tools);
            }

            // 9. Add assistant response to history
            String finalResponse = response.content();
            context.addMessage(new ConversationContext.Message(
                ConversationContext.Message.Role.ASSISTANT, finalResponse));

            return finalResponse;

        } catch (Exception e) {
            LOG.error("Chat processing failed for session {}", sessionId, e);
            return "抱歉，处理您的消息时出错了: " + e.getMessage();
        }
    }

    /**
     * Stream chat response (SSE).
     */
    public void chatStream(String sessionId, String message, StreamCallback callback) {
        // TODO: Implement streaming version
        String response = chat(sessionId, message);
        callback.onText(response);
        callback.onDone();
    }

    private String invokeToolSafely(ToolCall toolCall) {
        try {
            LOG.info("Invoking tool: {} with args: {}",
                toolCall.name(), toolCall.arguments());

            String result = toolRegistry.invoke(toolCall.name(), toolCall.arguments());

            LOG.debug("Tool {} returned: {}", toolCall.name(),
                result.length() > 100 ? result.substring(0, 100) + "..." : result);

            return result;
        } catch (Exception e) {
            LOG.error("Tool invocation failed: {}", toolCall.name(), e);
            return "{\"error\":\"工具调用失败: " + e.getMessage() + "\"}";
        }
    }

    /**
     * Get session metadata.
     */
    public Map<String, Object> getSessionInfo(String sessionId) {
        var context = contextManager.get(sessionId);
        return context != null ? context.getMetadata() : Map.of();
    }

    /**
     * Clear session.
     */
    public void clearSession(String sessionId) {
        contextManager.remove(sessionId);
        LOG.info("Session {} cleared", sessionId);
    }

    /**
     * Cleanup expired sessions.
     */
    public int cleanupExpiredSessions() {
        int count = contextManager.cleanupExpired();
        LOG.info("Cleaned up {} expired sessions", count);
        return count;
    }

    // Inner classes

    public interface StreamCallback {
        void onText(String text);
        void onToolCall(String toolName, Map<String, Object> args);
        void onToolResult(String result);
        void onDone();
        void onError(String error);
    }

    public record ToolCall(
        String id,
        String name,
        Map<String, Object> arguments
    ) {}

    /**
     * LLM client interface.
     */
    public interface LlmClient {
        LlmResponse chat(List<ConversationContext.Message> history,
                        com.jujin.freeway.commons.json.JsonArray tools);
    }

    /**
     * LLM response.
     */
    public record LlmResponse(
        String content,
        List<ToolCall> toolCalls
    ) {
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }

        public static LlmResponse text(String content) {
            return new LlmResponse(content, List.of());
        }

        public static LlmResponse withTools(List<ToolCall> toolCalls) {
            return new LlmResponse(null, toolCalls);
        }
    }

    /**
     * Simple in-memory watchlist service.
     */
    private static class SimpleWatchlistService implements AgentToolsImpl.WatchlistService {
        private final Set<String> watchlist = new HashSet<>();

        @Override
        public void add(String code, com.jujin.agent.data.Market market) {
            watchlist.add(code);
        }

        @Override
        public void remove(String code) {
            watchlist.remove(code);
        }

        @Override
        public List<Map<String, Object>> list() {
            return watchlist.stream()
                .map(code -> Map.<String, Object>of("code", code))
                .toList();
        }
    }
}
