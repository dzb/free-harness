package com.jujin.harness.app.portfolio;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.diagnosis.AnalysisEvidenceService;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.StockScore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Current portfolio factor exposure and score-factor attribution.
 *
 * <p>Not P&amp;L attribution: it re-scores current holdings, weights their score
 * dimensions / factor contributions by current market value, and says so in
 * {@code method} / {@code caveats}. Financial facts are not inferred from the UI.
 */
public final class PortfolioFactorAttributionService {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioFactorAttributionService.class);

    private final AccountTradingService trading;
    private final AccountStore accounts;
    private final BatchScoreEngine scores;

    @Inject
    public PortfolioFactorAttributionService(AccountTradingService trading, AccountStore accounts,
                                             BatchScoreEngine scores) {
        this.trading = trading;
        this.accounts = accounts;
        this.scores = scores;
    }

    public Map<String, Object> attribution(String accountId) {
        var acct = accounts.account(accountId);
        if (acct == null) throw new IllegalArgumentException("账户不存在: " + accountId);
        var state = trading.state(accountId, 1);
        String profile = AnalysisEvidenceService.normalizeStyle(acct.investStyle());
        var byCode = new LinkedHashMap<String, StockScore>();
        var failed = new ArrayList<String>();
        for (var h : state.holdings()) {
            if (scores == null) { failed.add(h.code()); continue; }
            try {
                var s = scores.scoreStock(StockIdentity.of(h.code(), Market.detect(h.code())));
                if (s != null) byCode.put(h.code(), s); else failed.add(h.code());
            } catch (Exception e) {
                LOG.warn("portfolio factor score failed for {}: {}", h.code(), e.getMessage());
                failed.add(h.code());
            }
        }
        return compute(state.holdings(), byCode, acct.investStyle(), profile,
            state.cash(), state.totalValue(), failed);
    }

    /** Pure attribution used by tests. Weights use total portfolio incl. cash as denominator. */
    static Map<String, Object> compute(List<AccountTradingService.Holding> holdings,
                                       Map<String, StockScore> scores,
                                       String style, String profile, BigDecimal cash,
                                       BigDecimal totalValue, List<String> failedCodes) {
        double total = totalValue == null ? 0 : totalValue.doubleValue();
        double cashValue = cash == null ? 0 : cash.doubleValue();
        if (total <= 0) total = cashValue;
        var flags = new ArrayList<String>();
        if (holdings == null || holdings.isEmpty()) flags.add("no-holdings");
        if (failedCodes != null && !failedCodes.isEmpty()) {
            for (String code : failedCodes) flags.add("holding-without-score:" + code);
        }
        double scoredWeight = 0, investedWeight = 0;
        var dims = new LinkedHashMap<String, Double>();
        var contrib = new LinkedHashMap<String, Double>();
        var coverageWeighted = 0.0;
        var compositeWeighted = 0.0;
        var positions = new ArrayList<Map<String, Object>>();
        for (var h : (holdings == null ? List.<AccountTradingService.Holding>of() : holdings)) {
            double mv = h.marketValue() == null ? 0 : h.marketValue().doubleValue();
            double w = total > 0 ? mv / total : 0;
            investedWeight += w;
            if ("cost".equals(h.priceSource())) flags.add("market-value-at-cost:" + h.code());
            var s = scores == null ? null : scores.get(h.code());
            var row = new LinkedHashMap<String, Object>();
            row.put("code", h.code()); row.put("name", h.name()); row.put("shares", h.shares());
            row.put("marketValue", mv); row.put("weight", round4(w));
            row.put("priceSource", h.priceSource()); row.put("scored", s != null);
            if (s != null) {
                scoredWeight += w;
                var ds = dimensionScores(s);
                for (var e : ds.entrySet()) {
                    if (e.getValue() != null) dims.merge(e.getKey(), w * e.getValue(), Double::sum);
                }
                for (var e : s.factorContributions().getOrDefault(profile, Map.of()).entrySet()) {
                    if (e.getValue() != null) contrib.merge(e.getKey(), w * e.getValue(), Double::sum);
                }
                Double cov = s.scoreCoverage().get(profile);
                coverageWeighted += w * (cov == null ? 1.0 : cov);
                compositeWeighted += w * s.compositeFor(profile);
            }
            positions.add(row);
        }
        if (scoredWeight > 0) {
            for (var e : dims.entrySet()) e.setValue(round4(e.getValue() / scoredWeight));
            for (var e : contrib.entrySet()) e.setValue(round4(e.getValue() / scoredWeight));
            coverageWeighted = coverageWeighted / scoredWeight;
            compositeWeighted = compositeWeighted / scoredWeight;
        } else {
            coverageWeighted = 0;
            compositeWeighted = 0;
        }
        var sortedContrib = new ArrayList<>(contrib.entrySet());
        sortedContrib.sort(Comparator.comparingDouble(
            (Map.Entry<String, Double> e) -> Math.abs(e.getValue())).reversed());
        var sortedContribMap = new LinkedHashMap<String, Double>();
        for (var e : sortedContrib) sortedContribMap.put(e.getKey(), e.getValue());
        if (scoredWeight <= 0) flags.add("no-scored-holdings");
        if (total <= 0) flags.add("total-value-zero");
        var out = new LinkedHashMap<String, Object>();
        out.put("schemaVersion", "portfolio-factor-attribution-v1");
        out.put("asOf", TimeUtils.nowCn().toString());
        out.put("accountStyle", style == null ? "" : style);
        out.put("profileId", profile);
        out.put("method", "current_score_exposure_weighted_by_market_value");
        out.put("totalValue", round2(total));
        out.put("cashWeight", round4(total > 0 ? cashValue / total : 0));
        out.put("investedWeight", round4(investedWeight));
        out.put("scoredWeight", round4(scoredWeight));
        out.put("unscoredWeight", round4(Math.max(0, investedWeight - scoredWeight)));
        out.put("compositeScore", scoredWeight > 0 ? round4(compositeWeighted) : null);
        out.put("coverage", scoredWeight > 0 ? round4(coverageWeighted) : null);
        out.put("dimensionExposure", dims);
        out.put("factorAttribution", sortedContribMap);
        out.put("positions", positions);
        out.put("flags", flags);
        out.put("caveats", List.of(
            "当前评分敞口，不是已实现收益归因（无 PnL attribution）",
            "权重 = 持仓市值/组合总资产（含现金），因子贡献按已评分持仓权重归一",
            "使用当前风格评分与当前市值，不是历史 PIT 暴露",
            "无实时一致价时以成本价估值，对应 market-value-at-cost:<code> flag"));
        return out;
    }

    private static Map<String, Double> dimensionScores(StockScore s) {
        var d = new LinkedHashMap<String, Double>();
        d.put("technical", s.techScore()); d.put("fundamental", s.fundamentalScore());
        d.put("sentiment", s.sentimentScore()); d.put("flow", s.flowScore());
        d.put("valuation", s.valuationScore()); d.put("value", s.valueScore());
        d.put("momentum", s.momentumScore()); d.put("garp", s.garpScore());
        d.put("aigu", s.aiguScore()); d.put("entryTiming", s.entryTimingScore());
        return d;
    }

    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
