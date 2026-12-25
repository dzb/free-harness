package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.web.SseHub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 诊断完成事件流（内存环形缓冲 + SSE 广播）。
 *
 * <p>用途：{@code run_diagnosis} 是异步的，用户得知道"什么时候好了"。这里把
 * {@code diagnosis.done} 事件存最近 {@value #KEEP} 条，WebUI 走既有 SSE，
 * TUI 在下一次输入前用 {@code GET /api/diagnosis/events?after=<seq>} 拉增量
 * （游标 = 单调序号，不做时间比较，避免时钟漂移）。
 */
public final class DiagnosisEventFeed {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisEventFeed.class);

    /** 保留条数（够 TUI 补看即可，不做持久化）。 */
    static final int KEEP = 64;

    private final SseHub sse;
    private final AtomicLong seq = new AtomicLong();
    private final ArrayDeque<Map<String, Object>> events = new ArrayDeque<>();

    @Inject
    public DiagnosisEventFeed(SseHub sse) {
        this.sse = sse;
    }

    /** 无 SSE 的精简构造（单测）。 */
    public DiagnosisEventFeed() {
        this(null);
    }

    /** 兼容旧调用：事件无股票名称。 */
    public Map<String, Object> emit(String code, String decision, Object confidence, String diagId,
                                    boolean failed, String error) {
        return emit(code, null, decision, confidence, diagId, failed, error);
    }

    /** 记一条诊断完成/失败事件。{@code decision}/{@code confidence} 失败时可为 null。 */
    public Map<String, Object> emit(String code, String name, String decision, Object confidence,
                                    String diagId, boolean failed, String error) {
        var m = new LinkedHashMap<String, Object>();
        long s = seq.incrementAndGet();
        m.put("seq", s);
        m.put("type", failed ? "diagnosis.failed" : "diagnosis.done");
        m.put("code", code);
        if (name != null && !name.isBlank()) m.put("name", name);
        m.put("decision", decision);
        m.put("confidence", confidence);
        m.put("diagId", diagId);
        if (error != null) m.put("error", error);
        m.put("at", System.currentTimeMillis());
        synchronized (events) {
            events.addLast(m);
            while (events.size() > KEEP) events.removeFirst();
        }
        if (sse != null) {
            try {
                sse.broadcast("event: diagnosis\ndata: " + JsonUtils.toJson(m) + "\n\n");
            } catch (Exception e) {
                LOG.debug("SSE broadcast failed: {}", e.getMessage());
            }
        }
        return m;
    }

    /** 返回 seq &gt; after 的事件与当前游标。 */
    public Map<String, Object> since(long after) {
        var out = new ArrayList<Map<String, Object>>();
        synchronized (events) {
            for (var e : events) {
                if (((Number) e.get("seq")).longValue() > after) out.add(e);
            }
        }
        var m = new LinkedHashMap<String, Object>();
        m.put("events", List.copyOf(out));
        m.put("cursor", seq.get());
        return m;
    }

    public long cursor() { return seq.get(); }
}
