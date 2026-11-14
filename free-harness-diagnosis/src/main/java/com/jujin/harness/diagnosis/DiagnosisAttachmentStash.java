package com.jujin.harness.diagnosis;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 诊断附件上下文暂存（chat → DAG 的单次传递通道）。
 *
 * <p>深度诊断从前端 SSE 进入（`/api/analysis/{code}/stream`），附件却在 chat 层
 * 解析——两段不在同一请求里。本类做短命暂存：chat 侧 put 后把 key 放
 * streamUrl，DAG 端点按 key 取回文本注入管线。TTL 10 分钟（一次诊断的时间
 * 尺度），取后即删（单次消费——不污染后续诊断）。
 */
public final class DiagnosisAttachmentStash {

    /** key → 附件文本（已抽取的 prompt 片段）。 */
    private static final Map<String, Entry> STASH = new ConcurrentHashMap<>();
    private static final long TTL_MS = 10 * 60_000L;

    private record Entry(String text, long createdAt) {}

    private DiagnosisAttachmentStash() {}

    /** 暂存并返回 key（chat 侧调用；key 由调用方生成，须为随机不可猜值）。 */
    public static void put(String key, String text) {
        purgeExpired();
        if (key != null && !key.isBlank() && text != null && !text.isBlank())
            STASH.put(key, new Entry(text, System.currentTimeMillis()));
    }

    /** 取回并删除（单次消费）；过期/缺失返回 null。 */
    public static String take(String key) {
        if (key == null || key.isBlank()) return null;
        Entry e = STASH.remove(key);
        if (e == null) return null;
        return System.currentTimeMillis() - e.createdAt() > TTL_MS ? null : e.text();
    }

    private static void purgeExpired() {
        long cutoff = System.currentTimeMillis() - TTL_MS;
        STASH.entrySet().removeIf(en -> en.getValue().createdAt() < cutoff);
    }

    /** 当前暂存条目数（测试/观测用）。 */
    public static int size() {
        purgeExpired();
        return STASH.size();
    }
}
