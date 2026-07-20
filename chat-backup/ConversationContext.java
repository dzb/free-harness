package com.jujin.agent.chat;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Conversation context manager - maintains multi-turn dialogue state.
 *
 * <p>Each conversation has:
 * <ul>
 *   <li>Message history (user/assistant exchanges)</li>
 *   <li>Session state (current stock, market, etc.)</li>
 *   <li>Entity tracking (mentioned stocks, topics)</li>
 * </ul>
 *
 * <p>Thread-safe: all operations use concurrent data structures.
 */
public class ConversationContext {

    private final String sessionId;
    private final List<Message> history;
    private final Map<String, Object> state;
    private final Set<String> mentionedStocks;
    private final Instant createdAt;
    private Instant lastAccessAt;

    public ConversationContext(String sessionId) {
        this.sessionId = sessionId;
        this.history = Collections.synchronizedList(new ArrayList<>());
        this.state = new ConcurrentHashMap<>();
        this.mentionedStocks = ConcurrentHashMap.newKeySet();
        this.createdAt = Instant.now();
        this.lastAccessAt = Instant.now();
    }

    /**
     * Add a message to history.
     */
    public void addMessage(Message message) {
        history.add(message);
        lastAccessAt = Instant.now();

        // Extract entities from message
        extractEntities(message);
    }

    /**
     * Get message history (last N messages).
     */
    public List<Message> getHistory(int last) {
        int size = history.size();
        int from = Math.max(0, size - last);
        synchronized (history) {
            return new ArrayList<>(history.subList(from, size));
        }
    }

    /**
     * Get all message history.
     */
    public List<Message> getHistory() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    /**
     * Update session state.
     */
    public void setState(String key, Object value) {
        state.put(key, value);
        lastAccessAt = Instant.now();
    }

    /**
     * Get session state.
     */
    public Object getState(String key) {
        return state.get(key);
    }

    /**
     * Get session state with default.
     */
    public Object getState(String key, Object defaultValue) {
        return state.getOrDefault(key, defaultValue);
    }

    /**
     * Remove state.
     */
    public void removeState(String key) {
        state.remove(key);
    }

    /**
     * Get current stock (if any).
     */
    public String getCurrentStock() {
        return (String) state.get("currentStock");
    }

    /**
     * Set current stock.
     */
    public void setCurrentStock(String code) {
        state.put("currentStock", code);
        if (code != null) {
            mentionedStocks.add(code);
        }
    }

    /**
     * Get current market (if any).
     */
    public String getCurrentMarket() {
        return (String) state.getOrDefault("currentMarket", "CN");
    }

    /**
     * Set current market.
     */
    public void setCurrentMarket(String market) {
        state.put("currentMarket", market);
    }

    /**
     * Get all mentioned stocks.
     */
    public Set<String> getMentionedStocks() {
        return new HashSet<>(mentionedStocks);
    }

    /**
     * Check if session is expired (idle for > 30 minutes).
     */
    public boolean isExpired() {
        return Instant.now().isAfter(lastAccessAt.plusSeconds(1800));
    }

    /**
     * Get session metadata.
     */
    public Map<String, Object> getMetadata() {
        var meta = new HashMap<String, Object>();
        meta.put("sessionId", sessionId);
        meta.put("messageCount", history.size());
        meta.put("createdAt", createdAt.toString());
        meta.put("lastAccessAt", lastAccessAt.toString());
        meta.put("currentStock", getCurrentStock());
        meta.put("currentMarket", getCurrentMarket());
        meta.put("mentionedStocks", new ArrayList<>(mentionedStocks));
        return meta;
    }

    // Private methods

    private void extractEntities(Message message) {
        if (message.role() != Message.Role.USER) {
            return;
        }

        String content = message.content();
        if (content == null) {
            return;
        }

        // Extract stock codes
        // CN: 6 digits
        var cnPattern = java.util.regex.Pattern.compile("\\b(\\d{6})\\b");
        var cnMatcher = cnPattern.matcher(content);
        while (cnMatcher.find()) {
            String code = cnMatcher.group(1);
            mentionedStocks.add(code);
            // Auto-set as current if it's the first mention
            if (getCurrentStock() == null) {
                setCurrentStock(code);
                setCurrentMarket("CN");
            }
        }

        // US: uppercase letters (3-5 chars)
        var usPattern = java.util.regex.Pattern.compile("\\b([A-Z]{2,5})\\b");
        var usMatcher = usPattern.matcher(content);
        while (usMatcher.find()) {
            String code = usMatcher.group(1);
            if (isLikelyStockCode(code)) {
                mentionedStocks.add(code);
                if (getCurrentStock() == null) {
                    setCurrentStock(code);
                    setCurrentMarket("US");
                }
            }
        }
    }

    private boolean isLikelyStockCode(String code) {
        // Filter out common words
        var commonWords = Set.of("THE", "AND", "OR", "NOT", "FOR", "TO", "IN", "ON", "AT");
        return !commonWords.contains(code);
    }

    /**
     * Message in conversation.
     */
    public record Message(
        Role role,
        String content,
        Instant timestamp,
        Map<String, Object> metadata
    ) {
        public Message(Role role, String content) {
            this(role, content, Instant.now(), new HashMap<>());
        }

        public enum Role {
            USER,
            ASSISTANT,
            SYSTEM,
            TOOL
        }
    }
}
