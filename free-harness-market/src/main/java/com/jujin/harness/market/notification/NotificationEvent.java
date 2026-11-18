package com.jujin.harness.market.notification;

import com.jujin.freeway.commons.json.JsonUtils;

import java.util.LinkedHashMap;

/** Events published to Freeway EventBus for frontend SSE notification. */
public sealed interface NotificationEvent {

    record DataCollectStarted(int watchlistSize) implements NotificationEvent {}
    record DataCollectProgress(String code, int current, int total, String name) implements NotificationEvent {}
    record DataCollectDone(int collected, int stocks) implements NotificationEvent {}
    record DataCollectFailed(String error) implements NotificationEvent {}

    record DiagnosisStarted(String code, String market) implements NotificationEvent {}
    record DiagnosisDone(String code, String market, String decision, int confidence, int position) implements NotificationEvent {}
    record DiagnosisFailed(String code, String error) implements NotificationEvent {}
    record FreshnessAlert(String code, String latestDate) implements NotificationEvent {}
    record PriceAlert(String code, String name, String direction, java.math.BigDecimal targetPrice, String message) implements NotificationEvent {}
    // ── 2026-11-19 S3-1：market/diagnosis 不再直接调 Webhook——只发布事件，
    //    webhook 发送（映射+去重后的文本）统一在 app 层 EventStreamModule ──
    /** 行情源恶化（主源熔断/大面积降级）——采集侧 1h 去重后发布。 */
    record SourceDegraded(String source, String detail) implements NotificationEvent {}
    /** 失效条件应验（持仓账户逐账户一条）。 */
    record InvalidationTriggered(String code, String name, String account, String detail) implements NotificationEvent {}
    /** 心跳盘后摘要。 */
    record HeartbeatSummary(String summary) implements NotificationEvent {}

    /**
     * Serialize to a JSON string for SSE output.
     */
    default String toSse() {
        var m = new LinkedHashMap<String, Object>();
        switch (this) {
            case DataCollectStarted s -> {
                m.put("type", "collect:start");
                m.put("watchlist", s.watchlistSize());
            }
            case DataCollectProgress p -> {
                m.put("type", "collect:progress");
                m.put("code", p.code());
                m.put("current", p.current());
                m.put("total", p.total());
                m.put("name", p.name() != null ? p.name() : "");
            }
            case DataCollectDone d -> {
                m.put("type", "collect:done");
                m.put("collected", d.collected());
                m.put("stocks", d.stocks());
            }
            case DataCollectFailed f -> {
                m.put("type", "collect:failed");
                m.put("error", f.error());
            }
            case DiagnosisStarted s -> {
                m.put("type", "analysis:start");
                m.put("code", s.code());
                m.put("market", s.market());
            }
            case DiagnosisDone d -> {
                m.put("type", "analysis:done");
                m.put("code", d.code());
                m.put("market", d.market());
                m.put("decision", d.decision());
                m.put("confidence", d.confidence());
                m.put("position", d.position());
            }
            case DiagnosisFailed f -> {
                m.put("type", "analysis:failed");
                m.put("code", f.code());
                m.put("error", f.error());
            }
            case FreshnessAlert a -> {
                m.put("type", "freshness:alert");
                m.put("code", a.code());
                m.put("latestDate", a.latestDate());
            }
            case PriceAlert a -> {
                m.put("type", "price:alert");
                m.put("code", a.code());
                m.put("name", a.name());
                m.put("direction", a.direction());
                m.put("targetPrice", a.targetPrice().toString());
                m.put("message", a.message());
            }
            case SourceDegraded s -> {
                m.put("type", "source:degraded");
                m.put("source", s.source());
                m.put("detail", s.detail());
            }
            case InvalidationTriggered t -> {
                m.put("type", "invalidation:triggered");
                m.put("code", t.code());
                m.put("name", t.name());
                m.put("account", t.account());
                m.put("detail", t.detail());
            }
            case HeartbeatSummary h -> {
                m.put("type", "heartbeat:summary");
                m.put("summary", h.summary());
            }
        }
        return JsonUtils.toJson(m);
    }
}
