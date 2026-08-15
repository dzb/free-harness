package com.jujin.agent.analyst.dag;

import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import com.jujin.agent.analyst.store.DiagnosisCheckpoint;
import com.jujin.agent.analyst.dag.KEY;
import com.jujin.agent.analyst.dag.NodeOutput;

/**
 * Pre-PM completeness gate — verifies all expected pipeline outputs
 * are present in FlowContext before the final decision.
 *
 * <p>Uses {@link DiagnosisCheckpoint#savedKeys()} as the canonical
 * contract of what the pipeline should produce. Missing keys are
 * reported so the PM can adjust confidence accordingly.
 */
public final class CompletenessGate {

    private static final Logger LOG = LoggerFactory.getLogger(CompletenessGate.class);

    public void check(FlowContext ctx) {
        String code = ctx.getAs(KEY.CODE);
        Set<String> expected = DiagnosisCheckpoint.prePmKeys();
        List<String> missing = new ArrayList<>();

        for (String key : expected) {
            if (ctx.get(key) == null) missing.add(key);
        }

        int present = expected.size() - missing.size();
        double completeness = expected.isEmpty() ? 100.0
            : present * 100.0 / expected.size();

        String summary = String.format("管线完整性: %d/%d (%.0f%%)",
            present, expected.size(), completeness);
        String sentiment = completeness >= 90 ? "bullish"
            : completeness >= 70 ? "neutral" : "bearish";
        NodeOutput.put(ctx, "completeness", summary, sentiment);

        if (!missing.isEmpty()) {
            LOG.warn("[{}] 管线信息缺失 {}/{}: {}", code, missing.size(),
                expected.size(), missing);
            LOG.info("[{}] MISSING KEYS: {}", code, missing);
        } else {
            LOG.info("[{}] 管线信息完整 {}/{}", code, present, expected.size());
        }
    }
}
