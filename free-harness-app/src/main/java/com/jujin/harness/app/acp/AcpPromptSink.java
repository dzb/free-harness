package com.jujin.harness.app.acp;

import com.jujin.harness.agent.runner.AgentRunner;

/** prompt 流式回调（由 server 转成 session/update）。 */
interface AcpPromptSink {

    void onDelta(String delta);

    void onToolUse(AgentRunner.ToolUse use);
}
