package com.jujin.harness.app.chat.event;

/** 聊天事件出口 — SSE、TUI、ACP 等传输的适配点。 */
@FunctionalInterface
public interface ChatEventSink {
    void emit(ChatEvent event) throws Exception;
}
