package com.jujin.harness.app.chat.subagent;

/**
 * 子代理执行接缝：同步跑一段只读研究并返回结论。
 *
 * <p>生产实现 = {@code ChatAgent.runSubagent}；抽成接口便于测试不启动 LLM/容器。
 */
@FunctionalInterface
public interface SubagentRunner {
    SubagentResult run(String prompt, String sessionId, String accountId);
}
