package com.jujin.harness.agent.tool;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工具返回的统一边界载体（模型仍只看到 {@link #text()}）。
 *
 * <p>四态：
 * <ul>
 *   <li>{@code ok} + 非 degraded：正常成功；</li>
 *   <li>{@code ok} + degraded：成功但数据降级（兜底源/截断/旧缓存），meta 带原因；</li>
 *   <li>{@code !ok}：失败（参数错误/执行异常/超时），text 为一句中文原因，
 *       meta.errorKind = {@link ToolErrorKind}（重试/契约熔断消费）；</li>
 *   <li>{@code legacy}：旧工具只返回字符串，状态未知——分类回落到文本启发式。</li>
 * </ul>
 *
 * <p>LLM 只消费 {@code text}；{@code ok/degraded/meta} 供执行账本、API、
 * 分类与 UI 消费，不进入 prompt（避免 token 膨胀与可读性下降）。
 */
public record ToolReply(String text, boolean ok, boolean degraded, boolean legacy,
                        Map<String, Object> meta) {

    public ToolReply {
        text = text == null ? "" : text;
        meta = meta == null ? Map.of() : Map.copyOf(meta);
    }

    /** 显式成功（新工具用）。 */
    public static ToolReply ok(String text) {
        return new ToolReply(text, true, false, false, Map.of());
    }

    public static ToolReply ok(String text, Map<String, Object> meta) {
        return new ToolReply(text, true, false, false, meta);
    }

    /** 成功但降级（兜底源/截断/旧数据）。 */
    public static ToolReply degraded(String text, String reason) {
        var m = new LinkedHashMap<String, Object>();
        if (reason != null && !reason.isBlank()) m.put("degradedReason", reason);
        return new ToolReply(text, true, true, false, m);
    }

    /** 失败（参数/异常/超时）——按文案推断错误类别。 */
    public static ToolReply error(String text) {
        return error(text, ToolErrorClassifier.infer(text));
    }

    /** 失败，显式指定错误类别（推荐：异常/超时/限流等可确定时用）。 */
    public static ToolReply error(String text, ToolErrorKind kind) {
        var m = new LinkedHashMap<String, Object>();
        m.put("errorKind", (kind != null ? kind : ToolErrorKind.OTHER).name());
        return new ToolReply(text, false, false, false, m);
    }

    /** 旧工具字符串（状态未知，分类回落到文本启发式）。 */
    public static ToolReply legacy(String text) {
        return new ToolReply(text, true, false, true, Map.of());
    }

    /** 只替换文本，状态保持不变（守卫警告注入等）。 */
    public ToolReply withText(String newText) {
        return new ToolReply(newText, ok, degraded, legacy, meta);
    }

    /**
     * 失败类别；成功/旧字符串为 null。
     *
     * <p>显式 {@code errorKind} 优先；旧数据/手写 meta 缺失时回落 OTHER。
     */
    public ToolErrorKind errorKind() {
        if (ok) return null;
        Object v = meta.get("errorKind");
        return v instanceof String s ? ToolErrorKind.parse(s) : ToolErrorKind.OTHER;
    }
}
