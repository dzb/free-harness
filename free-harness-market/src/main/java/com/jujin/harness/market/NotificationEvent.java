package com.jujin.harness.market;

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
        }
        return JsonUtils.toJson(m);
    }
}
