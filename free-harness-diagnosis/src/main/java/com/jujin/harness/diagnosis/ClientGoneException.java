package com.jujin.harness.diagnosis;

/**
 * SSE 消费者断连信号（审计 F-27 / 7.3）。
 *
 * <p>旧行为：stream handler 的 listener 吞掉一切发送异常 → 客户端早已离开，
 * 诊断仍把整条 LLM 管线跑完并全额计费。现在 handler 在 send 失败时抛本异常，
 * {@code DiagnosisInterceptor} 捕获后先 {@code ctx.stop()}（并行分支于下个节点
 * 边界停下）再向上冒泡 → runGraph 以失败收场，结果不落缓存、不写记忆。
 */
public class ClientGoneException extends RuntimeException {

    public ClientGoneException(Throwable cause) {
        super("SSE client disconnected", cause);
    }
}
