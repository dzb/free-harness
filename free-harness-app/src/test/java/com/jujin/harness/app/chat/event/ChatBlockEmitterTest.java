package com.jujin.harness.app.chat.event;

import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.LlmUsage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatBlockEmitterTest {

    @Test
    void emitsTextToolAndUsageThroughOneSink() {
        List<ChatEvent> events = new ArrayList<>();
        var emitter = new ChatBlockEmitter(events::add, "sess", "run");

        emitter.onDelta("hello");
        emitter.onDelta(" world");
        emitter.onToolUse(new AgentRunner.ToolUse("web_search", "{}", "timeout", 10,
            AgentRunner.ToolUse.Status.TIMEOUT, null));
        emitter.onUsage(new LlmUsage(100, 20, 30));

        assertEquals("message.start", events.get(0).event());
        assertEquals("message.delta", events.get(1).event());
        assertEquals("message.delta", events.get(2).event());
        assertEquals("tool.start", events.get(3).event());
        assertEquals("tool.end", events.get(4).event());
        var toolEnd = events.get(4);
        assertEquals(true, toolEnd.payload().get("isError"));
        assertEquals("TIMEOUT", toolEnd.legacy().get("toolStatus"));
        assertEquals("usage.update", events.get(5).event());
        assertEquals("run", events.get(0).reasonId());
    }
}
