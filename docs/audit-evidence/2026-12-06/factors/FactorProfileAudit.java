import com.jujin.harness.strategy.Factor;
import com.jujin.harness.strategy.GateRules;
import com.jujin.harness.strategy.IndustryScoreNormalizer;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.jujin.harness.strategy.Factor.*;

public final class FactorProfileAudit {
    private static final List<Set<Factor>> GROUPS = List.of(
        EnumSet.of(PE, PB, PS, DIVIDEND),
        EnumSet.of(EPS_GROWTH, REV_GROWTH, ROE, GROSS_MARGIN, NET_MARGIN, STABILITY,
            CURRENT_RATIO, DEBT, REVENUE_SCALE, ASSET_SCALE, TRUE_PROFIT, CASH_QUALITY,
            EQUITY_MULTIPLIER, SECTOR_EARNINGS),
        EnumSet.of(MOMENTUM, PRICE52W, VOLUME, VOL_PRICE_DIV, MOMENTUM_LEADERSHIP),
        EnumSet.of(REVERSAL, ACCUMULATION, ROADMAP, COUNTER_STRIKE, SUPPLY_EXHAUST,
            CHIP_PROFIT, OVERHEAD_PRESSURE),
        EnumSet.of(SENTIMENT, FLOW, SECTOR_HEAT)
    );

    private static EnumMap<Factor, Double> neutralFactors() {
        var factors = new EnumMap<Factor, Double>(Factor.class);
        for (var factor : Factor.values()) {
            factors.put(factor, Factor.NEUTRAL);
        }
        return factors;
    }

    @SuppressWarnings("unchecked")
    private static void printWeights(ScoringProfile profile) throws ReflectiveOperationException {
        // There is no public weight accessor. All scores below use the public production API.
        var field = ScoringProfile.class.getDeclaredField("factorWeights");
        field.setAccessible(true);
        var weights = (Map<Factor, Double>) field.get(profile);
        double total = weights.values().stream().mapToDouble(Math::abs).sum();
        long active = weights.values().stream().filter(weight -> weight != 0).count();
        System.out.printf("%s: %d, %.2f", profile, active, total);
        for (var group : GROUPS) {
            double groupSum = group.stream()
                .mapToDouble(factor -> Math.abs(weights.getOrDefault(factor, 0.0)))
                .sum();
            System.out.printf(", %.2f%%", 100 * groupSum / total);
        }
        System.out.println();
    }

    private static void printDistribution(ScoringProfile profile) {
        var scores = new ArrayList<Double>();
        for (int financial = 0; financial <= 100; financial += 25) {
            for (int technical = 0; technical <= 100; technical += 25) {
                var factors = neutralFactors();
                for (var factor : List.of(ROE, EPS_GROWTH, REV_GROWTH)) {
                    factors.put(factor, (double) financial);
                }
                for (var factor : List.of(MOMENTUM, VOLUME, PRICE52W)) {
                    factors.put(factor, (double) technical);
                }
                scores.add(profile.score(StockFactors.of(factors)));
            }
        }
        Collections.sort(scores);
        System.out.printf("%s: %.3f, %.3f, %.3f, %.3f, %.3f%n", profile,
            scores.get(0), scores.get(6), scores.get(12), scores.get(18), scores.get(24));
    }

    private static void printValuePeers() {
        var rows = new ArrayList<Map.Entry<StockScore, Double>>();
        for (double raw : List.of(40.0, 40.0, 40.0, 75.0, 90.0)) {
            String code = "stock-" + rows.size();
            // normalize() consumes only the code and the input composite score for this fixture.
            var stock = new StockScore(code, code, "X", 50, 50, 50, 50, raw, 50, 50, 50, 50, 50);
            rows.add(Map.entry(stock, raw));
        }
        for (var tags : List.of(List.<String>of(), List.of("X"))) {
            var output = IndustryScoreNormalizer.normalize(rows, code -> tags);
            System.out.printf("VALUE peers, tags=%s: %s%n", tags,
                output.stream().map(row -> String.format("%.4f", row.getValue())).toList());
        }
    }

    private static void printCoverage() {
        var sparse = new EnumMap<Factor, Double>(Factor.class);
        sparse.put(CHIP_PROFIT, 50.0);
        sparse.put(OVERHEAD_PRESSURE, 50.0);
        for (var factors : List.of(sparse, neutralFactors())) {
            factors.put(EPS_GROWTH, 100.0);
            var input = StockFactors.of(factors);
            System.out.printf("GARP, available=%d: %.3f%n", input.available(),
                ScoringProfile.GARP.score(input));
        }
    }

    private static EnumMap<Factor, Double> valueGateControl() {
        var factors = new EnumMap<Factor, Double>(Factor.class);
        factors.put(PE, 30.0);
        factors.put(PB, 30.0);
        factors.put(PS, 30.0);
        factors.put(DIVIDEND, 60.0);
        factors.put(ROE, 50.0);
        return factors;
    }

    private static void printValueGateControls() {
        var baseline = valueGateControl();
        System.out.println("VALUE gate, baseline: " + GateRules.valueClassPass(StockFactors.of(baseline)));
        for (var changed : List.of(Map.entry(PS, 78.72), Map.entry(DIVIDEND, 15.0))) {
            var factors = valueGateControl();
            factors.put(changed.getKey(), changed.getValue());
            System.out.printf("VALUE gate, only %s=%s: %b%n", changed.getKey(), changed.getValue(),
                GateRules.valueClassPass(StockFactors.of(factors)));
        }
        var limits = Map.of(PE, 40.0, PB, 40.0, PS, 65.0, DIVIDEND, 20.0, ROE, 15.0);
        System.out.println("VALUE gate, all four limits equal: "
            + GateRules.valueClassPass(StockFactors.of(limits)));
        for (var missing : List.of(List.of(PS), List.of(ROE), List.of(DIVIDEND), List.of(PE), List.of(PE, PB))) {
            var factors = valueGateControl();
            missing.forEach(factors::remove);
            System.out.printf("VALUE gate, missing %s: %b%n", missing,
                GateRules.valueClassPass(StockFactors.of(factors)));
        }
        System.out.printf("Batch GARP financial quality gate, zero filings: %b%n",
            GateRules.valueQualityPass(List.of()));
    }

    private static void printEqualValuationPeers() {
        var rows = new ArrayList<Map.Entry<StockScore, Double>>();
        var valueGates = new ArrayList<Boolean>();
        for (int quality : List.of(20, 20, 20, 80, 100)) {
            var factors = neutralFactors();
            factors.put(PE, 30.0);
            factors.put(PB, 30.0);
            factors.put(PS, 30.0);
            factors.put(DIVIDEND, 60.0);
            for (var factor : GROUPS.get(1)) {
                boolean negativeWeight = factor == DEBT || factor == EQUITY_MULTIPLIER;
                factors.put(factor, (double) (negativeWeight ? 100 - quality : quality));
            }
            String code = "stock-" + rows.size();
            var input = StockFactors.of(factors);
            valueGates.add(GateRules.valueClassPass(input));
            var stock = StockScore.fromFactors(code, code, "X", input);
            rows.add(Map.entry(stock, stock.valueScore()));
        }
        System.out.println("VALUE gates at equal valuation: " + valueGates);
        for (var tags : List.of(List.<String>of(), List.of("X"))) {
            var normalized = IndustryScoreNormalizer.normalize(rows, code -> tags);
            System.out.printf("VALUE at equal PE/PB/PS/DIVIDEND, tags=%s: %s%n", tags,
                normalized.stream().map(row -> String.format("%.4f", row.getValue())).toList());
        }
    }

    private static void printZeroWeightCoverage() {
        var factors = new EnumMap<Factor, Double>(Factor.class);
        for (var factor : List.of(CHIP_PROFIT, OVERHEAD_PRESSURE, REVERSAL)) {
            factors.put(factor, 100.0);
        }
        var input = StockFactors.of(factors);
        System.out.printf("GARP, all available weights zero, available=%d: %.3f%n",
            input.available(), ScoringProfile.GARP.score(input));
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        Locale.setDefault(Locale.ROOT);
        var all = EnumSet.noneOf(Factor.class);
        for (var group : GROUPS) {
            if (!Collections.disjoint(all, group)) {
                throw new IllegalStateException("A factor belongs to more than one audit group");
            }
            all.addAll(group);
        }
        if (!all.equals(EnumSet.allOf(Factor.class))) {
            throw new IllegalStateException("Update audit groups for the current factor enum");
        }

        System.out.println("Factors: " + all.size());
        System.out.println("Profile: active, total |weight|, valuation, financial, technical, pattern, news/flow/sector");
        for (var profile : ScoringProfile.values()) {
            printWeights(profile);
        }
        System.out.println("Synthetic cross section (n=25): minimum, Q1, median, Q3, maximum");
        for (var profile : ScoringProfile.values()) {
            printDistribution(profile);
        }
        printValuePeers();
        printCoverage();
        printValueGateControls();
        printEqualValuationPeers();
        printZeroWeightCoverage();
    }
}
