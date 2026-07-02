package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Saves/resumes FlowContext state so interrupted diagnoses can continue
 * from the last completed node instead of restarting.
 *
 * <p>Checkpoint file: {@code market/checkpoint/{code}_{market}.json}
 */
final class DiagnosisCheckpoint {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisCheckpoint.class);
    private static final Path DIR = Path.of(System.getProperty("user.home"),
        ".freeway-agent", "market", "checkpoint");

    private DiagnosisCheckpoint() {}

    /** Keys serialized to checkpoint — strings and numbers only. */
    private static final Set<String> SAVED_KEYS = buildSavedKeys();

    private static Set<String> buildSavedKeys() {
        var keys = new LinkedHashSet<String>();
        // Setup
        keys.add(KEY.CODE); keys.add(KEY.MARKET); keys.add(KEY.NAME);
        keys.add("collect_summary"); keys.add("collect_sentiment");
        // 7 analyst outputs
        for (var a : AnalystRegistry.ALL) {
            keys.add(a.role() + "_summary");
            keys.add(a.role() + "_sentiment");
        }
        // Quality gate
        keys.add(KEY.DATA_QUALITY_SUMMARY);
        keys.add("quality_gate_summary"); keys.add("quality_gate_sentiment");
        keys.add(KEY.QUALITY_FAILURE_COUNT);
        // Manager
        keys.add("manager_summary"); keys.add("manager_sentiment");
        keys.add(KEY.THESIS);
        // Debate (3 rounds × 2 sides × 4 fields)
        for (int r = 0; r < 3; r++) {
            for (var side : new String[]{"bull", "bear"}) {
                keys.add(side + "-" + r + "-argument");
                keys.add(side + "-" + r + "-sentiment");
                keys.add(KEY.debate_summary(side, r));
                keys.add(KEY.debate_conviction(side, r));
            }
        }
        // Investment plan (detail fields embedded in plan text)
        keys.add(KEY.INVESTMENT_PLAN);
        keys.add("plan_summary"); keys.add("plan_sentiment");
        // Trader (detail fields embedded in trading plan text)
        keys.add(KEY.TRADING_PLAN);
        keys.add("trader_summary"); keys.add("trader_sentiment");
        // Risk debate (2 rounds × 3 stances × position+argument+sentiment+summary)
        for (int r = 0; r < 2; r++) {
            for (var stance : new String[]{"aggressive", "conservative", "neutral"}) {
                keys.add("risk-" + stance + "-" + r + "-argument");
                keys.add(KEY.risk_position(stance, r));
                keys.add("risk-" + (stance.equals("aggressive") ? "agg" : stance.equals("conservative") ? "con" : "neu") + "-" + r + "-sentiment");
                keys.add("risk-" + (stance.equals("aggressive") ? "agg" : stance.equals("conservative") ? "con" : "neu") + "-" + r + "-summary");
            }
        }
        // PM
        keys.add(KEY.PM_DECISION);
        keys.add(KEY.PM_CONFIDENCE);
        keys.add(KEY.PM_REASONING);
        keys.add("pm_summary"); keys.add("pm_sentiment");
        keys.add(KEY.ALLOCATION_PCT);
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
}
