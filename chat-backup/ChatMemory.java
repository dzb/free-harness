package com.jujin.agent.chat;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Session-based conversation history persistence.
 * Stores at ~/.freeway-agent/chat/{sessionId}.json — max 20 turns per session.
 */
public final class ChatMemory {

    private final Path baseDir = Path.of(
        System.getProperty("user.home"), ".freeway-agent", "chat");

    public ChatMemory() {
        try { Files.createDirectories(baseDir); } catch (IOException ignored) {}
    }

    /** Load conversation history for a session. Returns empty list if new. */
    public List<Map<String, Object>> load(String sessionId) {
        Path file = file(sessionId);
        if (!Files.exists(file)) return new ArrayList<>();
        try {
            String raw = Files.readString(file);
            JsonArray arr = JsonUtils.parseArray(raw);
            if (arr == null) return new ArrayList<>();
            List<Map<String, Object>> history = new ArrayList<>();
            for (int i = 0; i < arr.size(); i++) {
                Object item = arr.get(i);
                if (item instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) item;
                    history.add(new LinkedHashMap<>(m));
                }
            }
            return history;
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    /** Save conversation history for a session. Keeps last 20 messages. */
    public void save(String sessionId, List<Map<String, Object>> history) {
        List<Map<String, Object>> trimmed = history.size() > 20
            ? history.subList(history.size() - 20, history.size()) : history;
        try {
            var arr = JsonUtils.array();
            for (var m : trimmed) arr.add(m);
            Files.writeString(file(sessionId), JsonUtils.stringify(arr));
        } catch (IOException ignored) {}
    }

    /** Delete a session's history. */
    public void clear(String sessionId) {
        try { Files.deleteIfExists(file(sessionId)); } catch (IOException ignored) {}
    }

    /** Append a single message to a session. */
    public void append(String sessionId, Map<String, Object> message) {
        var history = load(sessionId);
        history.add(message);
        save(sessionId, history);
    }

    private Path file(String sessionId) {
        return baseDir.resolve(sessionId.replaceAll("[^a-zA-Z0-9_-]", "_") + ".json");
    }
}
