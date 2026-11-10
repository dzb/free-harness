package com.jujin.harness.market.web;

import java.util.List;

/**
 * 搜索后端抽象 — 吸收自 Tianshu `web-search/types.ts` 的链式设计。
 *
 * <p>后端按配置序执行，第一个可用的非空结果胜出。凭据缺失（{@link #isAvailable()}
 * 为 false）的后端被静默跳过——让免费/零配置后端作为付费 API 的兜底。</p>
 *
 * <p>实现线程安全；每次调用独立。</p>
 */
public interface SearchBackend {

    /** 稳定标识，用于配置 `WEB_SEARCH_BACKENDS` 列表与结果归因。 */
    String name();

    /** false = 必需凭据/端点缺失，链直接跳过（不记错误）。 */
    boolean isAvailable();

    /**
     * 执行一次搜索。网络/HTTP 失败抛异常（链记录后落穿到下一后端）；
     * 合法的无结果返回空列表。
     */
    List<SearchResult> search(String query, int count, long timeoutMs) throws Exception;

    /** 归一化结果。summary 是给模型读的长摘要（可空）；authority/rerankScore 供加权引用。 */
    record SearchResult(
        String title,
        String url,
        String snippet,
        String summary,
        String date,
        String siteName,
        Double rerankScore,
        Integer authority
    ) {}
}
