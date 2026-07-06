package com.jujin.agent.app;

import com.jujin.freeway.boot.AppConfig;

/**
 * Unified config accessor — reads from the merged AppConfig loaded by AgentConfigLoader.
 *
 * <p>Priority (low → high):
 * <ol>
 *   <li>{@code ~/.freeway-agent/config.json}</li>
 *   <li>{@code application.properties}</li>
 *   <li>{@code FREEWAY_*} environment variables</li>
 *   <li>System properties ({@code -Dkey=value})</li>
 *   <li>CLI arguments ({@code --key=value})</li>
 * </ol>
 *
 * <p>Usage:
 * <pre>
 * Config.init(container.get(AppConfig.class));
 * int rounds = Config.getInt("diagnosis.debateRounds", 3);
 * </pre>
 */
public final class Config {

    private static volatile AppConfig config;

    private Config() {}

    /** Initialize with the resolved AppConfig from container. Call once at startup. */
    public static void init(AppConfig appConfig) {
        config = appConfig;
    }

    /** Get string value, or default if not found. */
    public static String get(String key, String defaultValue) {
        if (config == null) return defaultValue;
        String val = config.get(key);
        return val != null && !val.isBlank() ? val : defaultValue;
    }

    /** Get int value, or default if not found or invalid. */
    public static int getInt(String key, int defaultValue) {
        String val = get(key, null);
        if (val == null) return defaultValue;
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** Get boolean value, or default if not found. */
    public static boolean getBoolean(String key, boolean defaultValue) {
        String val = get(key, null);
        if (val == null) return defaultValue;
        return "true".equalsIgnoreCase(val) || "1".equals(val);
    }

    /**
     * Resolve API key with fallback chain.
     * Checks: llm.apiKey → LLM_API_KEY → DEEPSEEK_API_KEY (each at all levels)
     */
    public static String resolveApiKey() {
        // Try primary key
        String key = get("llm.apiKey", null);
        if (key != null && !key.isBlank()) return key;

        // Fallback to env vars (already handled by AppConfig cascade)
        key = get("LLM_API_KEY", null);
        if (key != null && !key.isBlank()) return key;

        key = get("DEEPSEEK_API_KEY", null);
        if (key != null && !key.isBlank()) return key;

        return null;
    }

    /**
     * Get LLM base URL with fallback.
     * Checks: llm.baseUrl → LLM_BASE_URL → default
     */
    public static String getLlmBaseUrl() {
        String url = get("llm.baseUrl", null);
        if (url != null && !url.isBlank()) return url;

        url = get("LLM_BASE_URL", null);
        if (url != null && !url.isBlank()) return url;

        return "https://api.deepseek.com/v1";
    }

    /**
     * Get LLM fast model with fallback.
     */
    public static String getLlmFastModel() {
        return get("llm.fastModel",
            get("LLM_FAST_MODEL", "deepseek-v4-flash"));
    }

    /**
     * Get LLM deep model with fallback.
     */
    public static String getLlmDeepModel() {
        return get("llm.deepModel",
            get("LLM_DEEP_MODEL", "deepseek-v4-pro"));
    }

    /**
     * Get LLM backup URL (optional).
     */
    public static String getLlmBackupUrl() {
        return get("llm.backupUrl",
            get("LLM_BACKUP_URL", null));
    }

    /**
     * Get debate rounds for diagnosis.
     */
    public static int getDiagnosisDebateRounds() {
        return getInt("diagnosis.debateRounds",
            getInt("DIAGNOSIS_DEBATE_ROUNDS", 3));
    }

    /**
     * Get risk debate rounds for diagnosis.
     */
    public static int getDiagnosisRiskRounds() {
        return getInt("diagnosis.riskRounds",
            getInt("DIAGNOSIS_RISK_ROUNDS", 2));
    }

    /**
     * Get invest style from profile.
     */
    public static String getInvestStyle() {
        return get("profile.investStyle",
            get("AGENT_INVEST_STYLE", "valueContrarian"));
    }

    /**
     * Check if debate compression is enabled.
     */
    public static boolean isDiagnosisDebateCompress() {
        return getBoolean("diagnosis.debateCompress",
            getBoolean("DIAGNOSIS_DEBATE_COMPRESS", false));
    }

    /**
     * Get webhook notification URL (optional).
     */
    public static String getNotifyWebhookUrl() {
        return get("notify.webhookUrl",
            get("NOTIFY_WEBHOOK_URL", null));
    }

    /**
     * Check if Infoway API is enabled.
     */
    public static boolean isInfowayEnabled() {
        String key = get("infoway.apiKey", null);
        if (key == null || key.isBlank()) return false;
        return getBoolean("infoway.enabled", true);
    }

    /**
     * Get Infoway API key (optional).
     */
    public static String getInfowayApiKey() {
        return get("infoway.apiKey",
            get("INFOWAY_API_KEY", null));
    }
}
