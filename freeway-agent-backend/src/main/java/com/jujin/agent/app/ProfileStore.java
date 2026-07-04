package com.jujin.agent.app;

import com.jujin.agent.analysis.InvestStyleProfile;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Simple user profile persistence — stores profile choice + basic user info
 * at ~/.freeway-agent/profile.json. Invest style may also be set via
 * AGENT_INVEST_STYLE env var (cascading: env > file > default).
 */
public final class ProfileStore {

    private static final Path FILE = Path.of(
        System.getProperty("user.home"), ".freeway-agent", "profile.json");

    private volatile Map<String, Object> cache;

    public ProfileStore() {
        try { Files.createDirectories(FILE.getParent()); } catch (IOException ignored) {}
    }

    /** Load the current user profile. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> load() {
        if (cache != null) return cache;
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("investStyle", envOr("AGENT_INVEST_STYLE", "valueContrarian"));
        defaults.put("capital", 500000);
        defaults.put("maxPositionPct", 20);
        defaults.put("horizon", "中长期");
        defaults.put("maxDrawdownPct", 15);
        defaults.put("liquidityNeed", "low");

        try {
            if (Files.exists(FILE)) {
                String raw = Files.readString(FILE);
                JsonObject saved = JsonUtils.parseObject(raw);
                if (saved != null) {
                    for (String k : defaults.keySet()) {
                        Object v = saved.get(k);
                        if (v != null && !k.equals("investStyle")) defaults.put(k, v);
                    }
                    // investStyle: env overrides all
                    String savedStyle = saved.getString("investStyle");
                    if (savedStyle != null && !savedStyle.isBlank()
                        && System.getenv("AGENT_INVEST_STYLE") == null) {
                        defaults.put("investStyle", savedStyle);
                    }
                }
            }
        } catch (IOException ignored) {}

        // Resolve to actual profile
        String styleId = (String) defaults.get("investStyle");
        InvestStyleProfile style = InvestStyleProfile.of(styleId);
        defaults.put("investStyleLabel", style.label());
        defaults.put("investStylePatron", style.patron());

        cache = Map.copyOf(defaults);
        return cache;
    }

    /** Save user profile. Only non-null fields in the map are written. */
    public void save(Map<String, Object> profile) {
        var m = new LinkedHashMap<>(load()); // start from current
        profile.forEach((k, v) -> { if (v != null) m.put(k, v); });
        m.remove("investStyleLabel");
        m.remove("investStylePatron");
        try {
            JsonObject o = JsonUtils.object();
            m.forEach(o::put);
            Files.writeString(FILE, JsonUtils.stringify(o));
        } catch (IOException ignored) {}
        cache = null; // invalidate
    }

    /** Get the resolved InvestStyleProfile. */
    public InvestStyleProfile getInvestStyle() {
        String id = (String) load().get("investStyle");
        return InvestStyleProfile.of(id);
    }

    private static String envOr(String key, String def) {
        String v = System.getenv(key);
        return v != null && !v.isBlank() ? v : def;
    }
}
