package com.jujin.harness.factor.dsl;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.FinDataEntity;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** 生产 provider 的 as-of 复权：只用 ≤ asOf 的因子，不看区间未来分红/送转。 */
class MarketFactorDataProviderPitTest {

    private static KLineBar bar(LocalDate d, String close) {
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return new BigDecimal(close); }
            @Override public BigDecimal high() { return new BigDecimal(close); }
            @Override public BigDecimal low() { return new BigDecimal(close); }
            @Override public BigDecimal close() { return new BigDecimal(close); }
            @Override public long volume() { return 0; }
        };
    }

    @SuppressWarnings("unchecked")
    private static double adjusted(MarketFactorDataProvider p, String code, KLineBar bar,
                                   LocalDate asOf) throws Exception {
        Field f = MarketFactorDataProvider.class.getDeclaredField("factorMaps");
        f.setAccessible(true);
        var maps = (Map<String, TreeMap<LocalDate, Double>>) f.get(p);
        var m = new TreeMap<LocalDate, Double>();
        m.put(LocalDate.parse("2026-01-01"), 1.0);   // 已发生
        m.put(LocalDate.parse("2026-06-01"), 2.0);   // asOf 之后的未来分红/送转
        maps.put(code, m);

        Method adjusted = MarketFactorDataProvider.class.getDeclaredMethod(
            "adjusted", String.class, KLineBar.class, LocalDate.class, String.class);
        adjusted.setAccessible(true);
        return (Double) adjusted.invoke(p, code, bar, asOf, "close");
    }

    @Test
    void fundamentalAsOfUsesObservedDateNotLatestRevision() {
        var reportDate = LocalDate.of(2026, 3, 31);
        var oldRev = new FinDataEntity("600519", reportDate, LocalDate.of(2026, 4, 20),
            null, null, new BigDecimal("10"), null, null, null, null, null, null,
            null, null, null, null, null, LocalDate.of(2026, 4, 20),
            LocalDate.of(2026, 4, 20));
        var correction = new FinDataEntity("600519", reportDate, LocalDate.of(2026, 4, 20),
            null, null, new BigDecimal("20"), null, null, null, null, null, null,
            null, null, null, null, null, LocalDate.of(2026, 4, 20),
            LocalDate.of(2026, 5, 20));
        assertEquals(10, MarketFactorDataProvider.latestVisibleFundamental(
            List.of(correction, oldRev), LocalDate.of(2026, 5, 1)).roe().intValue(),
            "before observed_date, a correction must not be visible");
        assertEquals(20, MarketFactorDataProvider.latestVisibleFundamental(
            List.of(correction, oldRev), LocalDate.of(2026, 5, 20)).roe().intValue());
    }

    @Test
    void qfqAsOfDoesNotUseFutureFactor() throws Exception {
        var p = new MarketFactorDataProvider(null, null, null, List::of);
        var bar = bar(LocalDate.parse("2026-02-01"), "10");

        // asOf 在 2 月：只能用 1 月的因子 1.0（2 月无新因子 → floor=1.0）
        assertEquals(10.0, adjusted(p, "600519", bar, LocalDate.parse("2026-03-01")),
            1e-9, "as-of 复权不得使用 6 月未来分红因子");

        // asOf 在 6 月之后：2 月 raw 10 × f(2月)=1 / f(asOf)=2 → 5（正常复权缩放）
        assertEquals(5.0, adjusted(p, "600519", bar, LocalDate.parse("2026-07-01")),
            1e-9);
    }

    @Test
    void rawWithoutFactorsIsNotFaked() throws Exception {
        var p = new MarketFactorDataProvider(null, null, null, List::of);
        var bar = bar(LocalDate.parse("2026-02-01"), "10");
        // 不注入 factorMaps：缺因子返回 raw
        Method adjusted = MarketFactorDataProvider.class.getDeclaredMethod(
            "adjusted", String.class, KLineBar.class, LocalDate.class, String.class);
        adjusted.setAccessible(true);
        assertEquals(10.0, (Double) adjusted.invoke(p, "no_factor", bar,
            LocalDate.parse("2026-03-01"), "close"), 1e-9);
    }

    @Test
    @SuppressWarnings("unchecked")
    void volumeIsNormalizedToSharesAcrossBoards() throws Exception {
        var p = new MarketFactorDataProvider(null, null, null, List::of);
        var d = LocalDate.of(2026, 2, 1);
        p.beginRange(d.toString(), d.toString());
        Field f = MarketFactorDataProvider.class.getDeclaredField("bars");
        f.setAccessible(true);
        var bars = (Map<String, List<KLineBar>>) f.get(p);
        bars.put("600001", List.of(new KLineStore.Bar(d, BigDecimal.TEN, BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.TEN, 1000L, BigDecimal.ZERO)));
        bars.put("688001", List.of(new KLineStore.Bar(d, BigDecimal.TEN, BigDecimal.TEN,
            BigDecimal.TEN, BigDecimal.TEN, 100_000L, BigDecimal.ZERO)));
        assertEquals(100_000.0, p.value("600001", d.toString(), "volume"), 1e-9,
            "non-688 canonical lots must convert to shares");
        assertEquals(100_000.0, p.value("688001", d.toString(), "volume"), 1e-9,
            "688 canonical shares stay shares");
    }
}
