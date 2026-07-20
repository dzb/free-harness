package com.jujin.agent.chat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages multiple conversation contexts.
 *
 * <p>Each user session gets a unique context that persists across requests.
 * Expired contexts are automatically cleaned up.
 */
public class ContextManager {

    private final Map<String, ConversationContext> contexts = new ConcurrentHashMap<>();

    /**
     * Get or create a conversation context.
     */
    public ConversationContext getOrCreate(String sessionId) {
        return contexts.computeIfAbsent(sessionId, ConversationContext::new);
    }

    /**
     * Get an existing context.
     */
    public ConversationContext get(String sessionId) {
        return contexts.get(sessionId);
    }

    /**
     * Remove a context.
     */
    public void remove(String sessionId) {
        contexts.remove(sessionId);
    }

    /**
     * Clean up expired contexts (idle > 30 minutes).
     */
    public int cleanupExpired() {
        var expired = contexts.entrySet().stream()
            .filter(e -> e.getValue().isExpired())
            .map(Map.Entry::getKey)
            .toList();

        expired.forEach(contexts::remove);
        return expired.size();
    }

    /**
     * Get active context count.
     */
    public int getActiveCount() {
        return contexts.size();
    }
}
