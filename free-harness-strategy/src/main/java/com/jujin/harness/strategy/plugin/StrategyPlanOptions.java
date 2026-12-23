package com.jujin.harness.strategy.plugin;

import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomFactorScorer;
import com.jujin.harness.factor.score.CustomScoringProfile;
import java.util.Map;

/**
 * Host request knobs for one backtest plan. Empty options reproduce plugin defaults.
 * Custom scoring is supplied by the host after it has resolved/pinned the profile.
 */
public record StrategyPlanOptions(
        Map<String, Object> params,
        CustomScoringProfile customProfile,
        CustomFactorScorer customScorer,
        CustomFactorPanelStore customPanels,
        Map<String, ?> customParams,
        boolean warmPanels) {

    public StrategyPlanOptions {
        params = params == null ? Map.of() : params;
        customParams = customParams == null ? Map.of() : customParams;
    }

    public static StrategyPlanOptions defaults() {
        return new StrategyPlanOptions(Map.of(), null, null, null, Map.of(), false);
    }

    public static StrategyPlanOptions fromParams(Map<String, Object> params) {
        return new StrategyPlanOptions(params, null, null, null, Map.of(), false);
    }
}
