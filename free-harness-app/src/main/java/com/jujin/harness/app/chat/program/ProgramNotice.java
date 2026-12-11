package com.jujin.harness.app.chat.program;

import com.jujin.freeway.commons.json.JsonObject;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 后台程序轮完成通知（会话级 inbox 单条）。
 *
 * <p>同一 {@code (source, taskId)} 合并：保留首次 id/createdAt；内容或状态变化重置
 * {@code readAt=0}，完全相同保留已读。title<=200、summary<=2000，控制字符剔除。
 */
public record ProgramNotice(
    String id,
    String sessionId,
    ProgramSource source,
    String taskId,
    Status status,
    String title,
    String summary,
    long createdAt,
    long readAt
) {

    public static final int MAX_TITLE = 200;
    public static final int MAX_SUMMARY = 2000;

    /** 通知状态（wire 小写）。 */
    public enum Status {
        SUCCESS, FAILED, CANCELLED, WAITING, BLOCKED;

        public String wire() { return name().toLowerCase(Locale.ROOT); }

        public static Status parse(String raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                return valueOf(raw.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    public ProgramNotice {
        id = clean(id, 64);
        sessionId = clean(sessionId, 64);
        taskId = clean(taskId, 128);
        title = clean(title, MAX_TITLE);
        summary = clean(summary, MAX_SUMMARY);
        if (source == null) throw new IllegalArgumentException("source 不能为空");
        if (status == null) throw new IllegalArgumentException("status 不能为空");
        if (createdAt < 0 || readAt < 0) {
            throw new IllegalArgumentException("时间戳不能为负");
        }
    }

    /** 同一来源 + 同一任务视为同一条通知。 */
    public String mergeKey() { return source.wire() + ":" + taskId; }

    public boolean unread() { return readAt == 0; }

    /** 内容/状态是否相同（决定合并时是否保留已读）。 */
    public boolean sameContent(ProgramNotice other) {
        return other != null && title.equals(other.title) && summary.equals(other.summary)
            && status == other.status;
    }

    public Map<String, Object> toMap() {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("sessionId", sessionId);
        m.put("source", source.wire());
        m.put("taskId", taskId);
        m.put("status", status.wire());
        m.put("title", title);
        m.put("summary", summary);
        m.put("createdAt", createdAt);
        m.put("readAt", readAt);
        return m;
    }

    /** 读侧容错：未知 source/status、缺 id 或非法字段返回 null（该条丢弃）。 */
    public static ProgramNotice fromJson(JsonObject o) {
        if (o == null) return null;
        try {
            ProgramSource source = ProgramSource.parse(o.getString("source"));
            Status status = Status.parse(o.getString("status"));
            String id = o.getString("id");
            if (source == null || status == null || id == null || id.isBlank()) return null;
            return new ProgramNotice(id, o.getString("sessionId"), source,
                o.getString("taskId"), status, o.getString("title"), o.getString("summary"),
                longOf(o.get("createdAt")), longOf(o.get("readAt")));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long longOf(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    /** 剔除控制字符（保留换行/制表）并截断。 */
    private static String clean(String s, int max) {
        if (s == null) return "";
        String out = s.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        return out.length() <= max ? out : out.substring(0, max);
    }
}
