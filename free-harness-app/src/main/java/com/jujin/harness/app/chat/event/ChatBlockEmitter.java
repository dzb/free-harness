package com.jujin.harness.app.chat.event;

import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.app.chat.ChatAgent;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ChatListener → ChatEventSink 的唯一装配点。
 *
 * <p>初始流与 HITL 续流共用它，避免两处各写一份 block index / tool status 逻辑。
 */
public final class ChatBlockEmitter implements ChatAgent.ChatListener {
    private final ChatEventSink sink;
    private final String sessionId;
    private final String runId;
    private final AtomicInteger blockIndex = new AtomicInteger(-1);
    private final AtomicInteger textBlockIndex = new AtomicInteger(-1);

    public ChatBlockEmitter(ChatEventSink sink, String sessionId, String runId) {
        this.sink = sink;
        this.sessionId = sessionId;
        this.runId = runId;
    }

    @Override
    public void onToolUse(AgentRunner.ToolUse use) {
        int useIdx = blockIndex.incrementAndGet();
        int resultIdx = blockIndex.incrementAndGet();
        String callId = "call-" + useIdx;
        try {
            sink.emit(ChatEvents.toolStart(sessionId, runId, useIdx, callId,
                use.tool(), use.argsSummary()));
            sink.emit(ChatEvents.toolEnd(sessionId, runId, resultIdx, callId,
                use.tool(), use.resultSummary(), use.elapsedMs(),
                use.status() != AgentRunner.ToolUse.Status.OK,
                use.status() == null ? "" : use.status().name()));
        } catch (Exception ignored) {
            // 传输断开不影响 agent 主流程；最终结果仍会落历史。
        }
    }

    @Override
    public void onDelta(String delta) {
        try {
            if (textBlockIndex.get() < 0) {
                int newIdx = blockIndex.incrementAndGet();
                textBlockIndex.set(newIdx);
                sink.emit(ChatEvents.textStart(sessionId, runId, newIdx));
            }
            sink.emit(ChatEvents.textDelta(sessionId, runId, textBlockIndex.get(), delta));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onUsage(com.jujin.harness.agent.runner.LlmUsage u) {
        try {
            sink.emit(ChatEvents.usage(sessionId, runId,
                u.promptTokens(), u.cacheHitTokens(), u.completionTokens()));
        } catch (Exception ignored) {
        }
    }
}
