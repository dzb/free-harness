package com.jujin.harness.market.web;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 搜索链与跑题守卫单测 — 全部离线（桩后端），不依赖网络。 */
class SearchChainTest {

    static SearchBackend.SearchResult r(String title, String url, String snippet) {
        return new SearchBackend.SearchResult(title, url, snippet, null, null, null, null, null);
    }

    static SearchBackend backend(String name, boolean available,
                                 List<SearchBackend.SearchResult> results, RuntimeException fail) {
        return new SearchBackend() {
            @Override public String name() { return name; }
            @Override public boolean isAvailable() { return available; }
            @Override public List<SearchBackend.SearchResult> search(String q, int c, long t) {
                if (fail != null) throw fail;
                return results;
            }
        };
    }

    @Test
    void firstAvailableNonEmptyWins() {
        var chain = new SearchChain(List.of(
            backend("empty", true, List.<SearchBackend.SearchResult>of(), null),
            backend("winner", true, List.of(r("查询相关标题", "https://x.com/a", "查询相关摘要")), null),
            backend("never", true, List.of(r("不该被调", "https://x.com/b", "")), null)), 5_000);
        var r = chain.run("查询", 5);
        assertEquals("winner", r.backend());
        assertEquals(1, r.results().size());
        assertTrue(r.offTopicFallback() == null);
    }

    @Test
    void unavailableSkippedSilently() {
        var chain = new SearchChain(List.of(
            backend("nokey", false, null, null),
            backend("fallback", true, List.of(r("查询相关标题", "https://x.com/a", "查询相关摘要")), null)), 5_000);
        var r = chain.run("查询", 5);
        assertEquals("fallback", r.backend());
        assertTrue(r.errors().isEmpty(), "不可用后端不应记错误: " + r.errors());
    }

    @Test
    void thrownErrorFallsThrough() {
        var chain = new SearchChain(List.of(
            backend("boom", true, null, new RuntimeException("网络炸了")),
            backend("fallback", true, List.of(r("查询相关标题", "https://x.com/a", "查询相关摘要")), null)), 5_000);
        var r = chain.run("查询", 5);
        assertEquals("fallback", r.backend());
        assertEquals(1, r.errors().size());
        assertEquals("boom", r.errors().get(0).backend());
    }

    @Test
    void offTopicFallsThroughAndDowngrades() {
        // DDG 降级返回泛结果：200 + 整批解析成功 + 与查询零相关
        var offTopic = List.of(r(" unrelated news ", "https://x.com/a", " totally different "));
        var chain = new SearchChain(List.of(
            backend("ddg", true, offTopic, null),
            backend("tavily", true, List.of(), null)), 5_000);  // 次后端空
        var r = chain.run("贵州茅台 三季报", 5);
        assertNull(r.backend(), "全落穿");
        assertTrue(r.results().isEmpty());
        assertNotNull(r.offTopicFallback(), "跑题批次应保留作降级兜底");
        assertEquals("ddg", r.offTopicFallback().backend());
    }

    @Test
    void offTopicQueryWithRealHitsPasses() {
        // 与查询相关的结果不应被误判跑题
        var chain = new SearchChain(List.of(
            backend("ddg", true, List.of(
                r("贵州茅台 2026 三季报点评", "https://x.com/a", "净利润同比与合同负债变化")), null)), 5_000);
        var r = chain.run("贵州茅台 三季报", 5);
        assertEquals("ddg", r.backend());
        assertEquals(1, r.results().size());
    }

    @Test
    void allBackendsExhaustedReportsErrors() {
        var chain = new SearchChain(List.of(
            backend("a", true, List.<SearchBackend.SearchResult>of(), null),
            backend("b", true, null, new RuntimeException("boom")),
            backend("c", false, null, null)), 5_000);
        var r = chain.run("查询", 5);
        assertNull(r.backend());
        assertEquals(2, r.errors().size());
    }

    // ── 跑题守卫边界 ─────────────────────────────────────────

    @Test
    void relevanceTokenize() {
        // 中文 2-gram；停用词剔除；英文整词
        var tokens = Relevance.tokenize("贵州茅台 的 三季报 earnings");
        assertTrue(tokens.contains("贵州"));
        assertTrue(tokens.contains("三季"));
        assertTrue(tokens.contains("earnings"));
        assertFalse(tokens.contains("的"));
    }

    @Test
    void relevanceEmptyTokensNeverFlags() {
        // 无法分词的查询保守放行（不判跑题）
        var results = List.of(r("random", "https://x.com", "nothing"));
        assertFalse(Relevance.isOffTopic("!!!", results));
    }
}
