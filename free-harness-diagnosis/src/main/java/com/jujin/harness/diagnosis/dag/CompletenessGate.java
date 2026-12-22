package com.jujin.harness.diagnosis.dag;
import com.jujin.harness.diagnosis.role.RoleCatalog;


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
        String code = ctx.getAs(DiagnosisKeys.CODE);
        String mode = PipelineContract.modeOf(ctx);
        // Use the run's EFFECTIVE round count: a 2-round run has no round-3/4 keys,
        // and demanding them would report a false shortfall.
        Set<String> expected = PipelineContract.prePmKeys(mode,
            PipelineContract.debateRoundsOf(ctx));
        List<String> missing = new ArrayList<>();
        int degraded = 0;
        for (String key : expected) {
            Object v = ctx.get(key);
            if (v == null || (v instanceof String str && str.isBlank())) {
                missing.add(key);
                continue;
            }
            // 存在但为占位文案 → "降级"而非"完整"（审计 6：旧实现一次 deepLlm 全挂
            // 仍可报 100% — 占位文本是合法值但代表可用性故障，必须可分辨）
            String sv = String.valueOf(v);
            if (DegradedSignals.isDegradedText(sv)) {
                degraded++;
            }
        }

        int present = expected.size() - missing.size();
        double completeness = expected.isEmpty() ? 100.0
            : present * 100.0 / expected.size();

        StringBuilder summary = new StringBuilder(String.format(
            "[%s] 管线完整性: %d/%d (%.0f%%)",
            mode, present, expected.size(), completeness));
        if (degraded > 0) summary.append("，").append(degraded).append(" 项降级占位");
        Object qv = ctx.get(DiagnosisKeys.QUALITY_FAILURE_COUNT);
        if (qv instanceof Number qn && qn.intValue() > 0) {
            summary.append("；质量门失败 ").append(qn.intValue()).append("/7");
        }
        if (!missing.isEmpty()) {
            // PM 需要知道具体缺什么，而不只是一个数字/百分比。
            summary.append("；缺失: ").append(String.join(", ",
                missing.subList(0, Math.min(8, missing.size()))));
            if (missing.size() > 8) summary.append(" 等").append(missing.size()).append("项");
        }
        String sentiment = completeness >= 90 ? "bullish"
            : completeness >= 70 ? "neutral" : "bearish";
        NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.NODE_COMPLETENESS,
            summary.toString(), sentiment);

        if (!missing.isEmpty()) {
            LOG.warn("[{}] {} 管线信息缺失 {}/{}: {}", code, mode, missing.size(),
                expected.size(), missing);
            LOG.info("[{}] MISSING KEYS: {}", code, missing);
        } else {
            LOG.info("[{}] {} 管线信息完整 {}/{}", code, mode, present, expected.size());
        }
    }
}
