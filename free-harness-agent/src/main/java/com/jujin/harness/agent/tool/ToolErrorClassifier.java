package com.jujin.harness.agent.tool;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.util.regex.Pattern;

/**
 * 工具错误分类器 —— 异常/文案 → {@link ToolErrorKind}。
 *
 * <p>顺序：异常类型优先（可判定的不猜），文案只作兜底；认不准一律 OTHER，
 * 不参与契约熔断、不自动重试（宁可不重试，也不误伤）。
 */
public final class ToolErrorClassifier {

    private static final Pattern STATUS_429 = Pattern.compile("\\b429\\b");
    private static final Pattern STATUS_401_403 = Pattern.compile("\\b(401|403)\\b");
    private static final Pattern STATUS_4XX = Pattern.compile("\\b4\\d{2}\\b");
    private static final Pattern STATUS_5XX = Pattern.compile("\\b5\\d{2}\\b");

    private ToolErrorClassifier() {
    }

    public static ToolErrorKind classify(Throwable error) {
        if (error == null) return ToolErrorKind.OTHER;
        if (error instanceof IllegalArgumentException) return ToolErrorKind.INVALID_ARGUMENT;
        if (error instanceof HttpTimeoutException || error instanceof SocketTimeoutException) {
            return ToolErrorKind.TIMEOUT;
        }
        if (error instanceof UnknownHostException) return ToolErrorKind.NETWORK;
        if (error instanceof ConnectException) return ToolErrorKind.NETWORK;
        if (error instanceof SecurityException) return ToolErrorKind.PERMISSION;
        if (error instanceof IOException) {
            // HTTP 客户端常把 429/5xx 包成 IOException；先看文案，认不出再归 NETWORK
            ToolErrorKind inferred = infer(fullMessage(error));
            return inferred == ToolErrorKind.OTHER ? ToolErrorKind.NETWORK : inferred;
        }
        return infer(fullMessage(error));
    }

    /** 文案 → 类别；用于 {@link ToolReply#error(String)} 与异常链兜底。 */
    public static ToolErrorKind infer(String text) {
        if (text == null || text.isBlank()) return ToolErrorKind.OTHER;
        String s = text.toLowerCase(java.util.Locale.ROOT);
        if (STATUS_429.matcher(s).find() || s.contains("rate limit") || s.contains("限流")
            || s.contains("too many requests")
            || s.contains("active transaction") || s.contains("database is locked")
            || s.contains("sqlite_busy") || s.contains("database is busy") || s.contains("db_busy")) {
            // DB 跨线程事务守卫的拒绝是可恢复的瞬时繁忙：只读工具按 RATE_LIMIT 做一次有界重试。
            return ToolErrorKind.RATE_LIMIT;
        }
        if (STATUS_401_403.matcher(s).find() || s.contains("unauthorized")
            || s.contains("forbidden") || s.contains("鉴权") || s.contains("未授权")) {
            return ToolErrorKind.AUTH;
        }
        if (STATUS_5XX.matcher(s).find() || s.contains("服务不可用")
            || s.contains("upstream unavailable")) {
            return ToolErrorKind.HTTP_5XX;
        }
        if (s.contains("参数缺失") || s.contains("缺少参数") || s.contains("missing required")
            || s.contains("missing parameter") || s.contains("required parameter")) {
            return ToolErrorKind.MISSING_ARGUMENT;
        }
        if (s.contains("参数非法") || s.contains("参数不合法") || s.contains("invalid argument")
            || s.contains("invalid parameter") || s.contains("unknown tool")
            || s.contains("未知工具")) {
            return ToolErrorKind.INVALID_ARGUMENT;
        }
        if (STATUS_4XX.matcher(s).find() || s.contains("bad request")
            || s.contains("not found")) {
            return ToolErrorKind.HTTP_4XX;
        }
        if (s.contains("timeout") || s.contains("timed out") || s.contains("超时")) {
            return ToolErrorKind.TIMEOUT;
        }
        if (s.contains("不可用") || s.contains("unavailable") || s.contains("connection reset")
            || s.contains("connection refused") || s.contains("connect timed out")) {
            return ToolErrorKind.UPSTREAM;
        }
        if (s.contains("无数据") || s.contains("无匹配") || s.contains("no data")
            || s.contains("empty result")) {
            return ToolErrorKind.NO_DATA;
        }
        if (s.contains("json") && (s.contains("parse") || s.contains("解析"))) {
            return ToolErrorKind.PARSE;
        }
        return ToolErrorKind.OTHER;
    }

    /**
     * Legacy string outcomes only (new tools should return ToolReply). Kept here,
     * not in AgentRunner: explicit ToolReply status is authoritative, text guessing
     * is a migration fallback. Business-specific error producers use ToolReply too.
     */
    public static boolean legacyOutcomeFailed(String output) {
        if (output == null || output.isBlank()) return false;
        String o = output.strip();
        return o.startsWith("Error:") || o.startsWith("Unknown tool") || o.startsWith("参数缺失")
            || o.contains("参数缺失或非法")
            || o.contains("不可用") || o.startsWith("无数据")
            || o.startsWith("无匹配");
    }

    /**
     * 旧字符串工具的保守分类：只把明确的错误前缀算契约错误，
     * 避免把成功载荷里的“不可用/无数据”说明误判成失败。
     */
    public static String legacyContractCategory(String text) {
        if (text == null) return null;
        String s = text.strip();
        if (s.startsWith("Error:") || s.startsWith("Unknown tool")
            || s.startsWith("参数缺失") || s.startsWith("缺少参数")
            || s.contains("参数缺失或非法") || s.startsWith("参数非法")) {
            ToolErrorKind kind = infer(s);
            return kind.contractError() ? kind.wire() : null;
        }
        return null;
    }

    private static String fullMessage(Throwable error) {
        var sb = new StringBuilder();
        Throwable current = error;
        for (int depth = 0; current != null && depth < 5; depth++) {
            if (current.getMessage() != null) sb.append(current.getMessage()).append(' ');
            sb.append(current.getClass().getSimpleName()).append(' ');
            current = current.getCause();
        }
        return sb.toString();
    }
}
