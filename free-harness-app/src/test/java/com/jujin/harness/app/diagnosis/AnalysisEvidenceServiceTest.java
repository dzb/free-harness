package com.jujin.harness.app.diagnosis;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnalysisEvidenceServiceTest {

    @TempDir
    Path tmp;

    @Test
    void customFactorPanelBecomesEvidenceWithCrossSectionPercentile() throws Exception {
        var registry = new FactorDslRegistry(tmp.resolve("factors"));
        assertTrue(registry.createDraft("quality_x", "质量X", "",
            "factor quality_x { value: close; }", List.of(), "test").ok());
        assertTrue(registry.markValidated("quality_x", 1, "validation-1").ok());
        assertTrue(registry.publish("quality_x", 1).ok());
        var panels = new CustomFactorPanelStore(tmp.resolve("panels"), registry, () -> "r-test");
        var key = panels.key("custom:quality_x@1", Map.of(), "CN");
        panels.write(key, "2026-12-23", Map.of("600519", 80.0, "000001", 20.0));

        var out = AnalysisEvidenceService.buildCustomFactors("600519", "2026-12-23",
            new ArrayList<>(), registry, panels);
        assertEquals(1, out.size());
        assertEquals("custom:quality_x@1", out.get(0).ref());
        assertEquals("质量X", out.get(0).name());
        assertEquals("published", out.get(0).status());
        assertEquals(80.0, out.get(0).value(), 1e-9);
        assertEquals(75.0, out.get(0).percentile(), 1e-9);
    }

    @Test
    void conditionalBaselineUsesHistoricalQuintileAndDisclosesSmallSample() {
        var start = LocalDate.of(2025, 1, 1);
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < 70; i++) {
            var price = java.math.BigDecimal.valueOf(100.0 * Math.pow(1.005, i));
            bars.add(new IndexKLineStore.Bar(start.plusDays(i), price, price, price, price, 1000));
        }
        var b = AnalysisEvidenceService.computeConditionalBaseline(bars, 20);
        assertNotNull(b);
        assertEquals("HS300", b.benchmark());
        assertEquals(20, b.horizonDays());
        assertEquals(70, b.sessions());
        assertTrue(b.condition().contains("trailing_20d_return_quintile"));
        assertTrue(b.upRate() > 0.99, "monotonic rising index has all positive 20d forward returns");
        assertTrue(b.medianForwardReturn() > 0);
        assertTrue(b.flags().contains("overlapping-windows"));
        assertTrue(b.flags().contains("multiple-conditions-tested"));
        assertNull(AnalysisEvidenceService.computeConditionalBaseline(bars.subList(0, 40), 20),
            "too little history must not invent a baseline");
    }

    @Test
    void customFactorEvidenceIsCappedAndFlagsOverflow() throws Exception {
        var registry = new FactorDslRegistry(tmp.resolve("many-factors"));
        var panels = new CustomFactorPanelStore(tmp.resolve("many-panels"), registry, () -> "r-test");
        for (int i = 0; i < AnalysisEvidenceService.MAX_CUSTOM_FACTOR_EVIDENCE + 1; i++) {
            String id = String.format("f%02d", i);
            assertTrue(registry.createDraft(id, id, "", "factor " + id + " { value: close; }",
                List.of(), "test").ok());
            assertTrue(registry.markValidated(id, 1, "v" + i).ok());
            var key = panels.key("custom:" + id + "@1", Map.of(), "CN");
            panels.write(key, "2026-12-23", Map.of("600519", (double) i));
        }
        var flags = new ArrayList<String>();
        var out = AnalysisEvidenceService.buildCustomFactors("600519", "2026-12-23", flags,
            registry, panels);
        assertEquals(AnalysisEvidenceService.MAX_CUSTOM_FACTOR_EVIDENCE, out.size());
        assertTrue(flags.contains("custom-factors-truncated:31"), flags.toString());
    }

    @Test
    void customFactorArtifactFailureGetsItsOwnFlag() {
        var registry = new FactorDslRegistry(tmp.resolve("bad-factor"));
        assertTrue(registry.createDraft("badread", "bad", "", "factor badread { value: close; }",
            List.of(), "test").ok());
        assertTrue(registry.markValidated("badread", 1, "v").ok());
        var panels = new CustomFactorPanelStore(tmp.resolve("bad-panels"), registry, () -> "r") {
            @Override public CustomFactorPanelStore.PanelKey key(String factorRef, Map<String, Object> params, String universe) {
                throw new IllegalStateException("boom");
            }
        };
        var flags = new ArrayList<String>();
        var out = AnalysisEvidenceService.buildCustomFactors("600519", "2026-12-23", flags,
            registry, panels);
        assertTrue(out.isEmpty());
        assertTrue(flags.contains("custom-factor-error:custom:badread@1"), flags.toString());
    }

    @Test
    void expandingQuintilesDoNotLetFutureReturnsRelabelHistory() {
        double[] past = new double[30];
        java.util.Arrays.fill(past, Double.NaN);
        for (int i = 20; i < 30; i++) past[i] = i - 20;
        var prefix = AnalysisEvidenceService.expandingQuintiles(java.util.Arrays.copyOf(past, 25), 20);
        var full = AnalysisEvidenceService.expandingQuintiles(past, 20);
        for (int i = 20; i < 25; i++) assertEquals(prefix[i], full[i],
            "future history must not change an earlier day's quantile bucket");
        // index 24 is labelled before indices 25..29 exist, so both runs agree by construction.
    }

    @Test
    void styleMappingMatchesScoringProfiles() {
        assertEquals("value", AnalysisEvidenceService.normalizeStyle("value"));
        assertEquals("momentum", AnalysisEvidenceService.normalizeStyle("trend"));
        assertEquals("garp", AnalysisEvidenceService.normalizeStyle("growth"));
        assertEquals("aigu", AnalysisEvidenceService.normalizeStyle("quant"));
    }

    @Test
    void buildsDeterministicFactorEvidenceFromScore() {
        var coverage = new LinkedHashMap<String, Double>();
        coverage.put("value", 0.74);
        var missing = new LinkedHashMap<String, List<String>>();
        missing.put("value", List.of("GROSS_MARGIN"));
        var contributions = new LinkedHashMap<String, Map<String, Double>>();
        contributions.put("value", Map.of("ROE", 3.2, "PB", -1.2));
        var score = new StockScore("600519", "贵州茅台", "白酒",
            55, 81, 50, 45, 78, 61, 67, 75, 30, 65, 42,
            Map.of(), coverage, missing, contributions);

        var a = AnalysisEvidenceService.fromScore("600519", LocalDate.of(2026, 12, 23),
            "value", "value", score, "2026-12-23T01:00:00Z", List.of("analytics-manifest-missing"));
        var b = AnalysisEvidenceService.fromScore("600519", LocalDate.of(2026, 12, 23),
            "value", "value", score, "2026-12-23T01:00:00Z", List.of("analytics-manifest-missing"));

        assertEquals(a.snapshotId(), b.snapshotId(), "同一输入必须得到同一快照 ID");
        var c = AnalysisEvidenceService.fromScore("600519", LocalDate.of(2026, 12, 23),
            "value", "value", score, "2026-12-24T09:00:00Z", List.of("analytics-manifest-missing"));
        assertEquals(a.snapshotId(), c.snapshotId(), "re-export timestamp is display metadata, not identity");
        var d = AnalysisEvidenceService.fromScore("600519", LocalDate.of(2026, 12, 23),
            "value", "value", score, "2026-12-23T01:00:00Z",
            List.of("analytics-manifest-missing", "score-error"));
        assertNotEquals(a.snapshotId(), d.snapshotId(), "quality flags must be part of identity");
        assertEquals(78.0, a.compositeScore(), 0.0001);
        assertEquals(0.74, a.coverage(), 0.0001);
        assertEquals(3.2, a.factorContributions().get("ROE"));
        assertTrue(a.flags().contains("low-coverage"));
        assertTrue(a.flags().contains("missing-factors"));
        assertTrue(a.flags().contains("analytics-manifest-missing"));
        assertTrue(a.promptText().contains("ROE +3.20"));
    }

    @Test
    void crossSectionComputesMarketAndIndustryPercentiles() {
        var rows = new ArrayList<KLineStore.CodeClose>();
        var industries = new HashMap<String, String>();
        var start = LocalDate.of(2026, 11, 1);
        for (int i = 0; i < 25; i++) {
            String c = String.format("%06d", 600000 + i);
            industries.put(c, i % 2 == 0 ? "行业A" : "行业B");
            double p0 = 10.0 + i;
            double p1 = p0 * (1.0 + i * 0.01);
            rows.add(new KLineStore.CodeClose(c, start, java.math.BigDecimal.valueOf(p0)));
            for (int d = 1; d < 20; d++)
                rows.add(new KLineStore.CodeClose(c, start.plusDays(d), java.math.BigDecimal.valueOf(p0)));
            rows.add(new KLineStore.CodeClose(c, start.plusDays(20), java.math.BigDecimal.valueOf(p1)));
        }
        var ctx = AnalysisEvidenceService.computeCrossSection("600005", start.plusDays(20),
            rows, industries);
        assertEquals(25, ctx.sampleSize());
        assertEquals("行业B", ctx.industry());
        assertEquals(12, ctx.industrySampleSize());
        assertEquals(0.05, ctx.return20d(), 1e-9);
        assertEquals(22.0, ctx.marketPercentile20d(), 1e-9);
        assertEquals(0.12, ctx.marketMedian20d(), 1e-9);
        assertEquals(0.96, ctx.marketBreadth20d(), 1e-9);
        assertNotNull(ctx.industryPercentile20d());
        assertTrue(ctx.flags().isEmpty(), ctx.flags().toString());
    }

    @Test
    void crossSectionExcludesStocksWhoseLastBarIsStale() {
        var rows = new ArrayList<KLineStore.CodeClose>();
        var industries = new HashMap<String, String>();
        var start = LocalDate.of(2026, 11, 1);
        for (int i = 0; i < 25; i++) {
            String c = String.format("%06d", 600000 + i);
            industries.put(c, "行业A");
            for (int d = 0; d <= 20; d++) {
                rows.add(new KLineStore.CodeClose(c, start.plusDays(d),
                    java.math.BigDecimal.valueOf(10 + i + d)));
            }
        }
        var stale = "600999";
        industries.put(stale, "行业A");
        for (int d = 0; d < 20; d++) {
            rows.add(new KLineStore.CodeClose(stale, start.plusDays(d),
                java.math.BigDecimal.valueOf(100 + d)));
        }
        var ctx = AnalysisEvidenceService.computeCrossSection("600005", start.plusDays(20),
            rows, industries);
        assertEquals(25, ctx.sampleSize());
        assertTrue(ctx.flags().contains("cross-section-stale-bars-excluded"));
    }

    @Test
    void crossSectionFlagsSmallSampleInsteadOfInventingPercentile() {
        var rows = List.of(
            new KLineStore.CodeClose("600000", LocalDate.of(2026, 11, 1),
                java.math.BigDecimal.TEN),
            new KLineStore.CodeClose("600000", LocalDate.of(2026, 12, 1),
                java.math.BigDecimal.valueOf(10.5)));
        var ctx = AnalysisEvidenceService.computeCrossSection("600000",
            LocalDate.of(2026, 12, 1), rows, Map.of());
        assertTrue(ctx.flags().contains("cross-section-sample-small"));
        assertNull(ctx.marketPercentile20d());
    }

    @Test
    void missingScoreEngineDegradesToFlaggedEmptyPack() {
        var p = new AnalysisEvidenceService(null).build("600519", Market.CN, "value");
        assertNotNull(p);
        assertNull(p.compositeScore());
        assertTrue(p.flags().contains("score-engine-unavailable"));
    }
}
