package com.jujin.harness.infra.web;

import java.util.ArrayList;
import java.util.List;

/**
 * 搜索链 — 吸收自 Tianshu `web-search/chain.ts`。
 *
 * <p>后端按序执行：第一个返回非空相关结果的可用后端胜出并短路。凭据缺失的
 * 后端静默跳过；空结果、跑题结果与抛错均记录后落穿。</p>
 *
 * <p>"跑题"是最危险的静默错误：HTTP 200 + 解析出整批结果 + 无一与查询相关。
 * 它必须像空结果一样落穿——否则链会把无关内容当答案交给模型。第一批跑题批次
 * 保留在 {@link ChainResult#offTopicFallback}，全部后端都无相关结果时**降级返回**
 * 并附显式标注，而不是丢弃。</p>
 */
public final class SearchChain {

    public record BackendError(String backend, String message) {}

    public record ChainResult(
        String backend,
        List<SearchBackend.SearchResult> results,
        List<BackendError> errors,
        OffTopicFallback offTopicFallback) {}

    public record OffTopicFallback(String backend, List<SearchBackend.SearchResult> results) {}

    private final List<SearchBackend> backends;
    private final long timeoutMs;

    public SearchChain(List<SearchBackend> backends, long timeoutMs) {
        this.backends = List.copyOf(backends);
        this.timeoutMs = timeoutMs;
    }

    /** 后端名 → 健康台账的 source 名（deepseek → deepseek-search）。 */
    static String healthSourceOf(String backendName) {
        if (backendName == null) return "unknown";
        return switch (backendName.toLowerCase()) {
            case "deepseek" -> "deepseek-search";
            case "ddg", "duckduckgo" -> "ddg";
            default -> backendName.toLowerCase();
        };
    }

    public ChainResult run(String query, int count) {
        var errors = new ArrayList<BackendError>();
        OffTopicFallback offTopic = null;
        for (SearchBackend backend : backends) {
            if (!backend.isAvailable()) continue;
            List<SearchBackend.SearchResult> results;
            long start = System.nanoTime();
            String healthSource = healthSourceOf(backend.name());
            try {
                results = backend.search(query, count, timeoutMs);
                com.jujin.harness.market.health.SourceHealth.record(healthSource, "search", true,
                    (System.nanoTime() - start) / 1_000_000L, null);
            } catch (Exception e) {
                com.jujin.harness.market.health.SourceHealth.record(healthSource, "search", false,
                    (System.nanoTime() - start) / 1_000_000L, e.getMessage());
                errors.add(new BackendError(backend.name(), e.getMessage()));
                continue;
            }
            if (results.isEmpty()) {
                com.jujin.harness.market.health.SourceHealth.record(healthSource, "search", false,
                    (System.nanoTime() - start) / 1_000_000L, "empty");
                errors.add(new BackendError(backend.name(), "empty"));
                continue;
            }
            if (Relevance.isOffTopic(query, results)) {
                if (offTopic == null) offTopic = new OffTopicFallback(backend.name(), results);
                errors.add(new BackendError(backend.name(), "off-topic"));
                continue;
            }
            return new ChainResult(backend.name(), results, List.copyOf(errors), null);
        }
        return new ChainResult(null, List.of(), List.copyOf(errors), offTopic);
    }
}
