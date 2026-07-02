package com.jujin.agent.analysis.analyst;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.SearchRouter;

/** Search-first model: pre-enrich context, then single chatStructured call. */
final class Tools {

    private Tools() {}

    /**
     * Pre-search with role-specific queries, enrich the analysis context.
     * The LLM receives a complete, deduplicated, fresh information package
     * and produces analysis in a single reliable call — no multi-round FC.
     *
     * @param router      SearchRouter with multi-source capability
     * @param role        analyst role (sentiment, news, policy, lockup, hotMoney, fundamentals)
     * @param stockName   stock name or code to search for
     * @param query1      primary search query (role-specific)
     * @param query2      secondary query (deeper angle) — may be null
     * @param market      market context
     */
    static String preSearch(SearchRouter router, String role, String stockName, String query1, String query2, Market market) {
        var sb = new StringBuilder();
        sb.append("=== 定向搜索信息 (多源/去重/7天内) ===\n");
        if (query1 != null && !query1.isBlank()) {
            var r1 = router.search(stockName + " " + query1, role, market, 7);
            sb.append(SearchRouter.format(r1));
        }
        if (query2 != null && !query2.isBlank()) {
            sb.append("\n---\n");
            var r2 = router.search(stockName + " " + query2, role, market, 7);
            sb.append(SearchRouter.format(r2));
        }
        return sb.toString();
    }
}
