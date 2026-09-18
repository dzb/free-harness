package com.jujin.harness.analyst.dag;

import com.jujin.freeway.flow.FlowContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Pre-PM completeness gate — verifies all outputs the current mode is expected
 * to produce are present in FlowContext before the final decision.
 *
 * <p>Expectations come from {@link PipelineContract#prePmKeys(String)}, keyed by
 * the run's mode. A light run is measured against light-mode outputs only;
 * otherwise every shallow diagnosis would be reported as severely incomplete.
 * Missing keys are reported so the PM can adjust confidence accordingly.
 */
public final class CompletenessGate {

    private static final Logger LOG = LoggerFactory.getLogger(CompletenessGate.class);

    public void check(FlowContext ctx) {
        String code = ctx.getAs(KEY.CODE);
        String mode = PipelineContract.modeOf(ctx);
        // Use the run's EFFECTIVE round count: a 2-round run has no round-3/4 keys,
        // and demanding them would report a false shortfall.
        Set<String> expected = PipelineContract.prePmKeys(mode,
            PipelineContract.debateRoundsOf(ctx));
        List<String> missing = new ArrayList<>();

        for (String key : expected) {
            if (ctx.get(key) == null) missing.add(key);
        }

        int present = expected.size() - missing.size();
        double completeness = expected.isEmpty() ? 100.0
            : present * 100.0 / expected.size();

        String summary = String.format("[%s] 管线完整性: %d/%d (%.0f%%)",
            mode, present, expected.size(), completeness);
        String sentiment = completeness >= 90 ? "bullish"
            : completeness >= 70 ? "neutral" : "bearish";
        NodeOutput.put(ctx, "completeness", summary, sentiment);

        if (!missing.isEmpty()) {
            LOG.warn("[{}] {} 管线信息缺失 {}/{}: {}", code, mode, missing.size(),
                expected.size(), missing);
            LOG.info("[{}] MISSING KEYS: {}", code, missing);
        } else {
            LOG.info("[{}] {} 管线信息完整 {}/{}", code, mode, present, expected.size());
        }
    }
}
