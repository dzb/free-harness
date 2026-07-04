package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.DiagnosisMemory;
import com.jujin.agent.analysis.InvestStyleProfile;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.SearchRouter;
import com.jujin.freeway.commons.json.JsonObject;

/**
 * Base for analysts that enrich context via {@link Tools#preSearch}.
 *
 * <p>Implements {@link #callLlm} with a pre-search step, and
 * leaves three additional hooks: {@link #preSearchQuery1}, {@link #preSearchQuery2},
 * and {@link #prompt}.
 */
public abstract class PreSearchAnalyst extends BaseAnalyst {

    protected final SearchRouter searchRouter;

    protected PreSearchAnalyst(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory);
        this.searchRouter = searchRouter;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        // Extract code and style for cache key
        String code = currentSession != null ? currentSession.code() : name;
        int ttl = InvestStyleProfile.of(currentInvestStyle).searchCacheTtlMinutes();
        String enriched = Tools.preSearch(currentStore, code, currentInvestStyle, ttl,
            searchRouter, node(), name != null ? name : "",
            preSearchQuery1(), preSearchQuery2(), market)
            + "\n\n" + context;
        return fastLlm.chatStructured(prompt(market), enriched);
    }

    /** Primary search query (role-specific). */
    protected abstract String preSearchQuery1();

    /** Secondary search query (deeper angle). */
    protected abstract String preSearchQuery2();
}
