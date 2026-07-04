package com.jujin.agent.analysis.analyst;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.SearchRouter;
import com.jujin.agent.data.store.LocalDataStore;

/** Search-first model: pre-enrich context, then single chatStructured call. */
final class Tools {

    private Tools() {}

    /**
     * Pre-search with role-specific queries, enrich the analysis context.
     * Results are cached via LocalDataStore's search cache (TTL 10 min).
     *
     * @param store      LocalDataStore for search cache access
     * @param code       stock code for cache key
     * @param router     SearchRouter with multi-source capability
     * @param role       analyst role
     * @param stockName  stock name or code to search for
     * @param query1     primary search query
     * @param query2     secondary query — may be null
     * @param market     market context
     */
    static String preSearch(LocalDataStore store, String code, SearchRouter router,
                            String role, String stockName,
                            String query1, String query2, Market market) {
        var sb = new StringBuilder();
        sb.append("=== 定向搜索信息 (多源/去重/7天内) ===\n");
        if (query1 != null && !query1.isBlank()) {
            sb.append(searchOrCache(store, code, router, role, stockName, query1, market));
        }
        if (query2 != null && !query2.isBlank()) {
            sb.append("\n---\n");
            sb.append(searchOrCache(store, code, router, role, stockName, query2, market));
        }
        return sb.toString();
    }

    private static String searchOrCache(LocalDataStore store, String code, SearchRouter router,
                                        String role, String stockName, String query, Market market) {
        if (store != null) {
            var cached = store.querySearchCache(code, role, query, market);
            if (cached != null) return cached;
        }
        var r = router.search(stockName + " " + query, role, market, 7);
        var formatted = SearchRouter.format(r);
        if (store != null) {
            store.putSearchCache(code, role, query, market, formatted);
        }
        return formatted;
    }
}
