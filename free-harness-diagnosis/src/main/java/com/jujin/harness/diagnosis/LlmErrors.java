package com.jujin.harness.diagnosis;

/**
 * LLM 错误统一分类（chat-demo errors.ts 对标）——分类与文案分离：同一"余额不足"
 * 在回答/上传场景措辞不同，所以这里只归类，不生成文案。
 */
public final class LlmErrors {

    private LlmErrors() {}

    public enum Condition {
        UNAUTHORIZED, INSUFFICIENT_BALANCE, TOO_LARGE,
        RATE_LIMITED, SERVER_BUSY, NETWORK, OTHER
    }

    /** API 面的小写码（SSE error 事件携带；前端按场景映射文案）。 */
    public static String code(Condition c) {
        return c.name().toLowerCase().replace('_', '-');
    }

    /** 按状态码归类；没有状态码（请求没到服务端）按网络问题处理。 */
    public static Condition classify(Throwable error) {
        if (error instanceof LlmClientDefault.LlmStatusException se) {
            return switch (se.status) {
                case 401 -> Condition.UNAUTHORIZED;
                case 402 -> Condition.INSUFFICIENT_BALANCE;
                case 413 -> Condition.TOO_LARGE;
                case 429 -> Condition.RATE_LIMITED;
                default -> se.status >= 500 ? Condition.SERVER_BUSY : Condition.OTHER;
            };
        }
        if (error instanceof java.io.IOException) return Condition.NETWORK;
        return Condition.OTHER;
    }

    /** 重试可能成功的情况：网络、限流、服务端繁忙；参数或鉴权类错误重试无用。 */
    public static boolean retryable(Throwable error) {
        var c = classify(error);
        return c == Condition.NETWORK || c == Condition.RATE_LIMITED || c == Condition.SERVER_BUSY;
    }
}
