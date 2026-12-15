package com.jujin.harness.app.factor;

import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomFactorScorer;
import com.jujin.harness.factor.score.CustomRefParams;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.strategy.BatchScoreEngine;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 默认筛选：CustomScoringProfile + BatchScoreEngine.scoreAllCustom。 */
public final class DefaultCustomScreenService implements CustomScreenService {

    private final CustomScoringProfileStore profiles;
    private final BatchScoreEngine engine;
    private final CustomFactorScorer scorer;
    private final CustomFactorPanelStore panels;

    public DefaultCustomScreenService(CustomScoringProfileStore profiles,
                                      BatchScoreEngine engine,
                                      CustomFactorScorer scorer,
                                      CustomFactorPanelStore panels) {
        this.profiles = profiles;
        this.engine = engine;
        this.scorer = scorer;
        this.panels = panels;
    }

    @Override
    public Map<String, Object> screen(String profileId, String date, Double minScore,
                                      Integer limit, Map<String, ?> params) {
        CustomScoringProfile profile = profiles.get(profileId);
        if (profile == null) return null;
        LocalDate asOf;
        try {
            asOf = LocalDate.parse(date);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("date 需为 YYYY-MM-DD");
        }
        if (asOf.isAfter(com.jujin.harness.market.TimeUtils.nowCn())) {
            throw new IllegalArgumentException("date 不得晚于今天");
        }
        int lim = limit == null ? 20 : limit;
        if (lim < 1 || lim > 100) throw new IllegalArgumentException("limit 需在 1-100");
        double min = minScore == null ? 0 : minScore;
        if (!Double.isFinite(min) || min < 0 || min > 100) {
            throw new IllegalArgumentException("minScore 需在 0-100");
        }
        // params 形态 + 逐 ref DSL 校验（非法/无 custom+params → IAE）。
        boolean hasCustom = profile.weights() != null && profile.weights().keySet().stream()
            .anyMatch(k -> k != null && k.startsWith("custom:"));
        if (hasCustom && panels == null) {
            throw new IllegalArgumentException("自定义因子面板服务未配置");
        }
        var registry = panels != null ? panels.registry() : null;
        var normalized = CustomRefParams.normalize(profile, registry, params);
        var batch = engine.scoreAllCustom(0, profile, scorer, panels, normalized, asOf,
            () -> false);
        // 自定义画像要求完整 coverage（partial 不排名）。
        var ranked = com.jujin.harness.factor.score.CustomFactorScreenRanker.rank(
            batch.scores(), 1.0, min, Integer.MAX_VALUE);
        int matched = ranked.size();
        var filtered = new ArrayList<Map<String, Object>>();
        for (var s : ranked) {
            if (filtered.size() >= lim) break;
            var row = new LinkedHashMap<String, Object>();
            row.put("code", s.code());
            row.put("name", s.name());
            row.put("score", Math.round(s.score() * 10000) / 10000.0);
            row.put("coverage", Math.round(s.coverage() * 10000) / 10000.0);
            row.put("missing", s.missing());
            filtered.add(row);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("profileId", profileId);
        out.put("date", date);
        out.put("matched", matched);
        out.put("rows", filtered);
        out.put("scanned", batch.scanned());
        out.put("scored", batch.scored());
        out.put("skipped", batch.skipped());
        out.put("errors", batch.errors());
        out.put("dbRejected", batch.dbRejected());
        return out;
    }
}
