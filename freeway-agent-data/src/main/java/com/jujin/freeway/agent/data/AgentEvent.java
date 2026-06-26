package com.jujin.freeway.agent.data;

import java.time.Instant;

/** Events published to Freeway EventBus for frontend SSE notification. */
public sealed interface AgentEvent {

    record DataCollectStarted(int watchlistSize) implements AgentEvent {}
    record DataCollectProgress(String code, int current, int total, String name) implements AgentEvent {}
    record DataCollectDone(int collected, int stocks) implements AgentEvent {}
    record DataCollectFailed(String error) implements AgentEvent {}

    record DiagnosisStarted(String code, String market) implements AgentEvent {}
    record DiagnosisDone(String code, String market, String decision, int confidence, int position) implements AgentEvent {}
    record DiagnosisFailed(String code, String error) implements AgentEvent {}

    /** Serialize to a JSON-friendly string for SSE output. */
    default String toSse() {
        return switch (this) {
            case DataCollectStarted s ->
                "{\"type\":\"collect:start\",\"watchlist\":" + s.watchlistSize() + "}";
            case DataCollectProgress p ->
                "{\"type\":\"collect:progress\",\"code\":\"" + p.code()
                + "\",\"current\":" + p.current() + ",\"total\":" + p.total()
                + ",\"name\":\"" + (p.name() != null ? p.name() : "") + "\"}";
            case DataCollectDone d ->
                "{\"type\":\"collect:done\",\"collected\":" + d.collected()
                + ",\"stocks\":" + d.stocks() + "}";
            case DataCollectFailed f ->
                "{\"type\":\"collect:failed\",\"error\":\"" + f.error() + "\"}";
            case DiagnosisStarted s ->
                "{\"type\":\"diagnosis:start\",\"code\":\"" + s.code()
                + "\",\"market\":\"" + s.market() + "\"}";
            case DiagnosisDone d ->
                "{\"type\":\"diagnosis:done\",\"code\":\"" + d.code()
                + "\",\"market\":\"" + d.market()
                + "\",\"decision\":\"" + d.decision()
                + "\",\"confidence\":" + d.confidence()
                + ",\"position\":" + d.position() + "}";
            case DiagnosisFailed f ->
                "{\"type\":\"diagnosis:failed\",\"code\":\"" + f.code()
                + "\",\"error\":\"" + f.error() + "\"}";
        };
    }
}
