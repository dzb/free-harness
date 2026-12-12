package com.jujin.harness.agent.tool;

/**
 * 工具错误类别 —— 工具边界、重试策略与死循环守卫共用的分类词汇。
 *
 * <p>吸收自 solon-ai {@code ErrorClassifier} 的“错误分类驱动重试/熔断”思路，
 * 但按异常类型/结构化 {@link ToolReply} 优先，文案匹配只作兜底。
 */
public enum ToolErrorKind {
    /** 缺少必填参数（模型可自纠，不重试工具） */
    MISSING_ARGUMENT,
    /** 参数非法/未知工具（模型可自纠，不重试工具） */
    INVALID_ARGUMENT,
    /** 返回体无法解析（模型/上游契约问题） */
    PARSE,
    /** 执行超时（不自动重试——重试会翻倍等待） */
    TIMEOUT,
    /** 连接失败/DNS/IO（只读工具可重试一次） */
    NETWORK,
    /** HTTP 4xx（非 429/401/403；通常不重试） */
    HTTP_4XX,
    /** HTTP 5xx（只读工具可重试一次） */
    HTTP_5XX,
    /** 限流（只读工具可重试一次，带退避） */
    RATE_LIMIT,
    /** 鉴权失败（不重试） */
    AUTH,
    /** 资源不存在（不重试） */
    NOT_FOUND,
    /** 查询成功但无数据（不重试） */
    NO_DATA,
    /** 上游数据源整体不可用（只读工具可重试一次） */
    UPSTREAM,
    /** 权限拒绝（不重试） */
    PERMISSION,
    /** 工具资源繁忙/排队超时（不重试；并发预算耗尽） */
    RESOURCE_BUSY,
    /** 认不出的错误（不参与契约熔断、不自动重试） */
    OTHER;

    /** 契约错误：同工具连续出现时由 ToolLoopGuard 第 4 层熔断。 */
    public boolean contractError() {
        return this == MISSING_ARGUMENT || this == INVALID_ARGUMENT || this == PARSE;
    }

    /** 只读工具是否值得自动重试一次（写工具永不自动重试；超时不翻倍等待）。 */
    public boolean retryableReadOnly() {
        return this == NETWORK || this == HTTP_5XX || this == RATE_LIMIT || this == UPSTREAM;
    }

    /** 守卫使用的稳定类别串（OTHER 固定 "other"，被守卫忽略）。 */
    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    /** 从 {@link ToolReply} meta 解析；未知/空返回 OTHER。 */
    public static ToolErrorKind parse(String value) {
        if (value == null || value.isBlank()) return OTHER;
        try {
            return valueOf(value.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return OTHER;
        }
    }
}
