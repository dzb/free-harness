package com.jujin.agent.analyst;

import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Saves/resumes FlowContext state so interrupted diagnoses can continue
 * from the last completed node instead of restarting.
 *
 * <p>Checkpoint file: {@code diagnosis/checkpoint/{code}_{market}.json}
 */
final class DiagnosisCheckpoint {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisCheckpoint.class);
    private static final Path DIR = Path.of(System.getProperty("user.home"),
        ".freeway-agent", "diagnosis", "checkpoint");
    private static final Path OLD_DIR = Path.of(System.getProperty("user.home"),
        ".freeway-agent", "market", "checkpoint");

    /** Max age for checkpoint files — older files are considered abandoned. */
    private static final Duration MAX_AGE = Duration.ofHours(24);

    static {
        migrateFromOldLocation();
        cleanupStale();
    }

    /** One-time migration from old market/checkpoint to diagnosis/checkpoint. */
    private static void migrateFromOldLocation() {
        if (!Files.exists(OLD_DIR)) return;
        if (Files.exists(DIR)) {
            // New location already exists; old can be cleaned up
            try (var files = Files.list(OLD_DIR)) {
                files.forEach(f -> { try { Files.delete(f); } catch (IOException ignored) {} });
            } catch (IOException ignored) {}
            try { Files.delete(OLD_DIR); } catch (IOException ignored) {}
            return;
        }
        try {
            Files.createDirectories(DIR.getParent());
            Files.move(OLD_DIR, DIR);
            LOG.info("Migrated checkpoints: {} → {}", OLD_DIR, DIR);
        } catch (IOException e) {
            LOG.warn("Checkpoint migration failed: {}", e.getMessage());
        }
    }

    private DiagnosisCheckpoint() {}

    /** Keys serialized to checkpoint — strings and numbers only. */
    private static final Set<String> SAVED_KEYS = buildSavedKeys();

    /** Expose for completeness gate — the canonical contract of pipeline outputs. */
    public static Set<String> savedKeys() { return SAVED_KEYS; }

    /** Keys expected before PM (completeness gate runs pre-PM, excludes PM output). */
    private static final Set<String> PRE_PM_KEYS = buildPrePmKeys();

    public static Set<String> prePmKeys() { return PRE_PM_KEYS; }

    private static Set<String> buildPrePmKeys() {
        var keys = new LinkedHashSet<>(SAVED_KEYS);
        // Remove PM output — completeness runs BEFORE finalDecide
        keys.remove(KEY.PM_DECISION);
        keys.remove(KEY.PM_CONFIDENCE);
        keys.remove(KEY.PM_REASONING);
        keys.remove(KEY.summary("pm"));
        keys.remove(KEY.sentiment("pm"));
        keys.remove(KEY.PM_POSITION);
        return Set.copyOf(keys);
    }

    private static Set<String> buildSavedKeys() {
        var keys = new LinkedHashSet<String>();
        // Setup
        keys.add(KEY.CODE); keys.add(KEY.MARKET); keys.add(KEY.NAME);
        keys.add(KEY.summary("collect")); keys.add(KEY.sentiment("collect"));
        // 7 analyst outputs
        for (var a : AnalystRegistry.ALL) {
            keys.add(KEY.summary(a.role()));
            keys.add(KEY.sentiment(a.role()));
        }
        // Quality gate
        keys.add(KEY.QUALITY_SUMMARY);
        keys.add(KEY.summary("quality_gate")); keys.add(KEY.sentiment("quality_gate"));
        keys.add(KEY.QUALITY_FAILURE_COUNT);
        // Assumptions
        keys.add(KEY.summary("assumptions")); keys.add(KEY.sentiment("assumptions"));
        // Manager
        keys.add(KEY.summary("manager")); keys.add(KEY.sentiment("manager"));
        keys.add(KEY.THESIS);
        // Debate (3 rounds × 2 sides × argument+conviction+confidence+sentiment+summary)
        for (int r = 0; r < 3; r++) {
            for (var side : new String[]{"bull", "bear"}) {
                keys.add(KEY.debate_argument(side, r));
                keys.add(KEY.debate_conviction(side, r));
                keys.add(KEY.debate_confidence(side, r));
                keys.add(KEY.debate_sentiment(side, r));
                keys.add(KEY.debate_summary(side, r));
            }
        }
        // Investment plan (detail fields embedded in plan text)
        keys.add(KEY.INVESTMENT_PLAN);
        keys.add(KEY.summary("plan")); keys.add(KEY.sentiment("plan"));
        // Catalyst hunter
        keys.add(KEY.summary("catalyst")); keys.add(KEY.sentiment("catalyst"));
        // Neutral debate
        keys.add(KEY.summary("neutral_debate")); keys.add(KEY.sentiment("neutral_debate"));
        // Observer
        keys.add(KEY.summary("observer")); keys.add(KEY.sentiment("observer"));
        // Trader (detail fields embedded in trading plan text)
        keys.add(KEY.TRADER_PLAN);
        keys.add(KEY.summary("trader")); keys.add(KEY.sentiment("trader"));
        // Risk debate (2 rounds × 3 stances × argument+position+confidence+sentiment+summary)
        for (int r = 0; r < 2; r++) {
            for (var stance : new String[]{"aggressive", "conservative", "neutral"}) {
                keys.add(KEY.risk_argument(stance, r));
                keys.add(KEY.risk_position(stance, r));
                keys.add(KEY.risk_confidence(stance, r));
                keys.add(KEY.risk_sentiment(stance, r));
                keys.add(KEY.risk_summary(stance, r));
            }
        }
        // PM
        keys.add(KEY.PM_DECISION);
        keys.add(KEY.PM_CONFIDENCE);
        keys.add(KEY.PM_REASONING);
        keys.add(KEY.summary("pm")); keys.add(KEY.sentiment("pm"));
        keys.add(KEY.PM_POSITION);
        // Risk metrics
        keys.add(KEY.VOLATILITY_METRICS);
        return Set.copyOf(keys);
    }

    static void save(String code, Market market, FlowContext ctx) {
        int count = 0;
        for (String key : SAVED_KEYS) if (ctx.get(key) != null) count++;
        LOG.info("Saving {} keys for {}", count, code);
        try {
            Files.createDirectories(DIR);
            var subset = new LinkedHashMap<String, Object>();
            for (String key : SAVED_KEYS) {
                Object v = ctx.get(key);
                if (v != null && (v instanceof String || v instanceof Number || v instanceof Boolean))
                    subset.put(key, v);
            }
            if (!subset.isEmpty()) {
                Path f = file(code, market);
                Files.writeString(f, JsonUtils.stringify(subset));
            }
        } catch (Exception e) {
            LOG.error("Save failed for {}", code, e);
        }
    }

    static boolean load(String code, Market market, FlowContext ctx) {
        Path f = file(code, market);
        if (!Files.exists(f)) return false;
        try {
            var data = JsonUtils.parseObject(Files.readString(f));
            if (data == null) return false;
            for (String key : data.keySet()) ctx.put(key, data.get(key));
            return true;
        } catch (IOException e) { return false; }
    }

    static void clear(String code, Market market) {
        try { Files.deleteIfExists(file(code, market)); } catch (IOException ignored) {}
    }

    private static Path file(String code, Market market) {
        return DIR.resolve(code + "_" + market.name() + ".json");
    }

    /**
     * Remove checkpoint files older than MAX_AGE.
     * Called once at class load to clean up abandoned checkpoints from crashed diagnoses.
     */
    static void cleanupStale() {
        if (!Files.exists(DIR)) return;
        Instant cutoff = Instant.now().minus(MAX_AGE);
        try (var files = Files.list(DIR)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                try {
                    FileTime lastMod = Files.getLastModifiedTime(f);
                    if (lastMod.toInstant().isBefore(cutoff)) {
                        Files.delete(f);
                        LOG.info("Cleaned stale checkpoint: {} (age {})",
                            f.getFileName(),
                            Duration.between(lastMod.toInstant(), Instant.now()).toHours() + "h");
                    }
                } catch (IOException ignored) {}
            }
        } catch (IOException ignored) {}
    }
}
