package com.jujin.agent.data;

/**
 * Metric events published via EventBus for centralized collection.
 *
 * <p>All metrics flow through EventBus to decouple business logic from
 * monitoring concerns. MetricsCollector subscribes to these events and
 * aggregates statistics exposed via {@code /api/metrics}.
 */
public sealed interface MetricEvent {

    /** Cache hit event — a key was found in cache. */
    record CacheHit(String cacheType, String key) implements MetricEvent {}

    /** Cache miss event — a key was not found in cache, triggering fetch. */
    record CacheMiss(String cacheType, String key) implements MetricEvent {}

    /** Adapter fetch latency — how long a data source took to respond. */
    record AdapterLatency(String adapterName, long milliseconds) implements MetricEvent {}

    /** Diagnosis started event. */
    record DiagnosisStarted(String code, String market, String mode) implements MetricEvent {}

    /** Diagnosis completed successfully. */
    record DiagnosisSuccess(String code, String market, long durationMs) implements MetricEvent {}

    /** Diagnosis failed with error. */
    record DiagnosisFailure(String code, String market, String error) implements MetricEvent {}

    /** LLM token usage event. */
    record LlmTokenUsage(String model, int tokensUsed, double estimatedCost) implements MetricEvent {}

    /** Data collection event. */
    record DataCollectionComplete(int stockCount, long durationMs) implements MetricEvent {}
}
