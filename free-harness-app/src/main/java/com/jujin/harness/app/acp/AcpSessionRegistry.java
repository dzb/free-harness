package com.jujin.harness.app.acp;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** ACP 会话映射：acp id ↔ ChatAgent 会话；busy/cancel 标志。 */
final class AcpSessionRegistry {

    static final class Session {
        final String acpId;
        final String chatSessionId;
        final String cwd;
        final AtomicBoolean busy = new AtomicBoolean();
        final AtomicBoolean cancelled = new AtomicBoolean();
        volatile boolean closed;
        volatile Thread activePrompt;

        Session(String acpId, String chatSessionId, String cwd) {
            this.acpId = acpId;
            this.chatSessionId = chatSessionId;
            this.cwd = cwd;
        }
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    void put(Session session) { sessions.put(session.acpId, session); }

    Session get(String acpId) { return acpId == null ? null : sessions.get(acpId); }

    Session remove(String acpId) { return acpId == null ? null : sessions.remove(acpId); }

    int size() { return sessions.size(); }

    java.util.Set<String> ids() { return new java.util.LinkedHashSet<>(sessions.keySet()); }
}
