package com.jujin.harness.app.acp;

import com.jujin.harness.app.chat.ChatAgent;
import java.util.function.BooleanSupplier;

/** ACP ↔ ChatAgent 接缝（测试可注入 fake）。 */
interface AcpAgentPort {

    /** 新建只读会话，返回 ChatAgent 的会话 id。 */
    String newSession(String cwd);

    ChatAgent.ChatResponse prompt(String chatSessionId, String text, AcpPromptSink sink);

    /** 取消检查接缝；默认实现忽略（测试/旧端口），生产桥在调用 ChatAgent 前检查。 */
    default ChatAgent.ChatResponse prompt(String chatSessionId, String text, AcpPromptSink sink,
                                          BooleanSupplier cancelled) {
        return prompt(chatSessionId, text, sink);
    }

    void cancel(String chatSessionId);

    void close(String chatSessionId);
}
