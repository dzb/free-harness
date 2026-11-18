package com.jujin.harness.diagnosis.analyst;

import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.search.SearchRouter;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonObject;

/**
 * Base for analysts that enrich context via {@link Tools#preSearch}.
 *
 * <p>Implements {@link #callLlm} with a pre-search step, and
 * leaves three additional hooks: {@link #preSearchQuery1}, {@link #preSearchQuery2},
 * and {@link #prompt}.
 */
public abstract class AnalystPreSearch extends AnalystBase {

    protected final SearchRouter searchRouter;

    protected AnalystPreSearch(LlmClient fastLlm, DiagnosisMemory memory, SearchRouter searchRouter) {
        super(fastLlm, memory);
        this.searchRouter = searchRouter;
    }

    @Override
    protected JsonObject callLlm(String context, String name, Market market) throws Exception {
        // Extract code and style for cache key
        String code = dataSession() != null ? dataSession().code() : name;
        int ttl = InvestStyleProfile.of(investStyle()).searchCacheTtlMinutes();
        String enriched = AnalystSearchTools.preSearch(dataStore(), code, investStyle(), ttl,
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
