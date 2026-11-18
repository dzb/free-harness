package com.jujin.harness.diagnosis.analyst;

import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.search.SearchRouter;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.CachedDataReader;

/** Search-first model: pre-enrich context, then single chatStructured call. */
final class AnalystSearchTools {

    private AnalystSearchTools() {}

    /**
     * Pre-search with role-specific queries, enrich the analysis context.
     * Results cached per investStyle with style-specific TTL.
     *
     * @param store       CachedDataReader for search cache access
     * @param code        stock code for cache key
     * @param investStyle investment style for cache partitioning
     * @param ttlMinutes  cache TTL in minutes (use InvestStyleProfile.searchCacheTtlMinutes())
     */
    static String preSearch(CachedDataReader store, String code, String investStyle, int ttlMinutes,
                            SearchRouter router, String role, String stockName,
                            String query1, String query2, Market market) {
        var sb = new StringBuilder();
        sb.append("=== 定向搜索信息 (东财新闻源/去重/7天内) ===\n");
        if (query1 != null && !query1.isBlank()) {
            sb.append(searchOrCache(store, code, investStyle, ttlMinutes,
                router, role, stockName, query1, market));
        }
        if (query2 != null && !query2.isBlank()) {
            sb.append("\n---\n");
            sb.append(searchOrCache(store, code, investStyle, ttlMinutes,
                router, role, stockName, query2, market));
        }
        return sb.toString();
    }

    private static String searchOrCache(CachedDataReader store, String code, String investStyle,
                                        int ttlMinutes, SearchRouter router, String role,
                                        String stockName, String query, Market market) {
        if (store != null && investStyle != null) {
            var cached = store.querySearchCache(code, investStyle, role, query, market);
            if (cached != null) return cached;
        }
        var r = router.search(stockName + " " + query, role, market, 7);
        var formatted = SearchRouter.format(r);
        if (store != null && investStyle != null) {
            store.putSearchCache(code, investStyle, role, query, market, formatted, ttlMinutes);
        }
        return formatted;
    }
}
