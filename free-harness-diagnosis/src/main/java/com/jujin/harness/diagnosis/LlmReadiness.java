package com.jujin.harness.diagnosis;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.util.Map;

/**
 * LLM availability gate — the single runtime source of truth.
 *
 * <p>Unlike the old bind-time check ({@code ConfigBootstrap.resolveApiKey()},
 * blind to {@code application.properties}/CLI/profile tiers), this reads
 * {@code @Symbol} from the merged {@code AppConfig} snapshot, so the routes
 * and the clients can never disagree. All LLM-dependent handlers inject this
 * and answer {@code 503} when the key is absent — routes are always bound.
 */
public final class LlmReadiness {

    /** Shared 503 body (same shape the old bind-time gate returned). */
    public static final Map<String, String> HELP = Map.of("error", "LLM not configured",
        "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");

    private final String apiKey;

    @Inject
    public LlmReadiness(@Symbol("${LLM_API_KEY:}") String apiKey) {
        this.apiKey = apiKey;
    }

    public boolean ready() {
        return apiKey != null && !apiKey.isBlank();
    }
}
