package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;

/**
 * Saves/resumes FlowContext state so interrupted diagnoses can continue
 * from the last completed node instead of restarting.
 *
 * <p>Checkpoint file: {@code market/checkpoint/{code}_{market}.json}
 */
final class DiagnosisCheckpoint {

    private static final Path DIR = Path.of(System.getProperty("user.home"),
        ".freeway-agent", "market", "checkpoint");

    private DiagnosisCheckpoint() {}

    /** Keys serialized to checkpoint — strings and numbers only. */
    private static final Set<String> SAVED_KEYS = buildSavedKeys();

    private static Set<String> buildSavedKeys() {
        var keys = new LinkedHashSet<String>();
        // Setup
        keys.add(DiagnosisKeys.CODE); keys.add(DiagnosisKeys.MARKET); keys.add(DiagnosisKeys.NAME);
        keys.add(DiagnosisKeys.COLLECT_SUMMARY);
        // 7 analyst outputs
        for (var a : AnalystRegistry.ALL) {
            keys.add(DiagnosisKeys.analystSummary(a.role()));
            keys.add(DiagnosisKeys.analystSentiment(a.role()));
        }
        // Quality gate
        keys.add(DiagnosisKeys.DATA_QUALITY_SUMMARY);
        keys.add(DiagnosisKeys.QUALITY_GATE_SUMMARY);
        keys.add(DiagnosisKeys.QUALITY_GATE_SENTIMENT);
        keys.add(DiagnosisKeys.QUALITY_FAILURES);
        // Manager
        keys.add(DiagnosisKeys.MANAGER_SUMMARY);
        keys.add(DiagnosisKeys.MANAGER_SENTIMENT);
        keys.add(DiagnosisKeys.THESIS);
        // Debate (3 rounds × 2 sides × 4 fields)
        for (int r = 0; r < 3; r++) {
            for (var side : new String[]{"bull", "bear"}) {
                keys.add(DiagnosisKeys.debateArgument(side, r));
                keys.add(DiagnosisKeys.debateSentiment(side, r));
                keys.add(DiagnosisKeys.debateSummary(side, r));
                keys.add(DiagnosisKeys.debateConviction(side, r));
            }
        }
        // Investment plan
        keys.add(DiagnosisKeys.INVESTMENT_PLAN);
        keys.add(DiagnosisKeys.PLAN_SUMMARY);
        keys.add(DiagnosisKeys.PLAN_SENTIMENT);
        keys.add(DiagnosisKeys.ENTRY_RANGE);
        keys.add(DiagnosisKeys.STOP_LOSS);
        keys.add(DiagnosisKeys.TARGET);
        keys.add(DiagnosisKeys.HORIZON);
        // Trader
        keys.add(DiagnosisKeys.TRADING_PLAN);
        keys.add(DiagnosisKeys.TRADER_SUMMARY);
        keys.add(DiagnosisKeys.ENTRY_METHOD);
        keys.add(DiagnosisKeys.MAX_POSITION);
        // Risk debate (2 rounds × 3 stances × position+argument+sentiment+summary)
        for (int r = 0; r < 2; r++) {
            for (var stance : new String[]{"aggressive", "conservative", "neutral"}) {
                keys.add(DiagnosisKeys.riskArgument(stance, r));
                keys.add(DiagnosisKeys.riskPosition(stance, r));
                keys.add(DiagnosisKeys.riskNodeSentiment(stance, r));
                keys.add(DiagnosisKeys.riskNodeSummary(stance, r));
            }
        }
        // PM
        keys.add(DiagnosisKeys.DECISION);
        keys.add(DiagnosisKeys.CONFIDENCE);
        keys.add(DiagnosisKeys.REASONING);
        keys.add(DiagnosisKeys.PM_SENTIMENT);
        keys.add(DiagnosisKeys.PM_SUMMARY);
        keys.add(DiagnosisKeys.POSITION);
        // Risk metrics
        keys.add(DiagnosisKeys.RISK_METRICS);
        return Set.copyOf(keys);
    }

    static void save(String code, Market market, FlowContext ctx) {
        int count = 0;
        for (String key : SAVED_KEYS) if (ctx.get(key) != null) count++;
        System.out.println("[Checkpoint] Saving " + count + " keys for " + code);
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
            System.err.println("[Checkpoint] Save failed: " + e.getMessage());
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
