package com.jujin.harness.market.normalize;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.normalize.SourceSpec.AmountUnit;
import com.jujin.harness.market.normalize.SourceSpec.VolumeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 入市唯一闸门：源口径 → canonical 换算 + 结构校验。**所有写库路径都必须过这里。**
 *
 * <p>校验项（不通过 → 该根丢弃、计数、日志采样前 5 条）：
 * <ol>
 *   <li>价 &gt; 0；</li>
 *   <li>high ≥ max(open, close) 且 low ≤ min(open, close)；</li>
 *   <li>volume ≥ 0（类型即整数手/股）；</li>
 *   <li>amount &gt; 0 时 {@code amount/(canonical股数×close)} 落在
 *       [{@value #AMOUNT_RATIO_MIN}, {@value #AMOUNT_RATIO_MAX}]——
 *       实测分布 0.994–1.005（600519 2024-11-18 0.9997），容差取 ±15% 抓万元/元、
 *       万股/手这类 100×/1e4× 错位；<b>amount==0 视为源未提供，只校验价与量</b>；</li>
 *   <li>同批 (code, trade_date) 不得重复（保留首根）。</li>
 * </ol>
 * 源口径未知（{@code VolumeUnit.UNKNOWN} / {@code Adjust.UNKNOWN}）→ 整批拒绝。
 */
public final class BarNormalizer {

    private static final Logger LOG = LoggerFactory.getLogger(BarNormalizer.class);

    /** amount/(股×价) 的下/上界（实测 0.994–1.005，±15% 留足日振幅）。 */
    static final double AMOUNT_RATIO_MIN = 0.85;
    static final double AMOUNT_RATIO_MAX = 1.15;

    /** 日志采样条数。 */
    static final int LOG_SAMPLE = 5;

    private BarNormalizer() {}

    /** 归一结果。 */
    public record Normalized(List<KLineBar> bars, int rejected, List<String> reasons) {}

    /** 空结果。 */
    public static Normalized empty() { return new Normalized(List.of(), 0, List.of()); }

    /**
     * 换算 + 校验。
     *
     * @param spec 源口径（null 视为未知 → 整批拒绝）
     */
    public static Normalized normalize(String code, SourceSpec spec, List<KLineBar> bars) {
        if (bars == null || bars.isEmpty()) return empty();
        if (spec == null || spec.volumeUnit() == VolumeUnit.UNKNOWN
                || spec.adjust() == SourceSpec.Adjust.UNKNOWN
                || spec.amountUnit() == AmountUnit.UNKNOWN) {
            String why = "spec-unknown(" + (spec != null ? spec.name() : "null") + ")";
            LOG.warn("[normalize] {} 源口径未知，拒绝入市 {} 根：{}", code, bars.size(), why);
            return new Normalized(List.of(), bars.size(), List.of(why));
        }

        var out = new ArrayList<KLineBar>(bars.size());
        var reasons = new ArrayList<String>();
        int rejected = 0;
        int logged = 0;
        Set<LocalDate> seen = new HashSet<>();

        for (KLineBar b : bars) {
            String why = rejectReason(code, spec, b);
            if (why == null && b != null && !seen.add(b.date())) why = "duplicate-date:" + b.date();
            if (why != null) {
                rejected++;
                if (logged < LOG_SAMPLE) {
                    reasons.add(why);
                    LOG.warn("[normalize] {} 丢弃 bar {}: {}", code,
                        b != null ? b.date() : "null", why);
                    logged++;
                }
                continue;
            }
            out.add(canonicalBar(code, spec, b));
        }
        return new Normalized(List.copyOf(out), rejected, List.copyOf(reasons));
    }

    /** 单根拒绝原因（null = 通过）。纯函数，可测。 */
    static String rejectReason(String code, SourceSpec spec, KLineBar b) {
        if (b == null || b.date() == null) return "null-bar";
        var o = b.open();
        var h = b.high();
        var l = b.low();
        var c = b.close();
        if (o == null || h == null || l == null || c == null) return "null-price";
        if (o.signum() <= 0 || h.signum() <= 0 || l.signum() <= 0 || c.signum() <= 0) {
            return "price<=0";
        }
        if (h.compareTo(o.max(c)) < 0) return "high<max(open,close)";
        if (l.compareTo(o.min(c)) > 0) return "low>min(open,close)";

        long nativeVolume = b.volume();
        if (nativeVolume < 0) return "volume<0";
        if (nativeVolume == 0 && !spec.supportsZeroVolume()) return "zero-volume-unsupported";

        long canonicalVolume = toCanonicalVolume(code, spec.volumeUnit(), nativeVolume);
        BigDecimal amount = toCanonicalAmount(spec.amountUnit(), b.amount());
        if (amount != null && amount.signum() > 0) {
            long shares = Canonical.toShares(code, canonicalVolume);
            if (shares <= 0) return "zero-volume-with-amount";
            double ratio = amount.doubleValue() / (shares * c.doubleValue());
            if (ratio < AMOUNT_RATIO_MIN || ratio > AMOUNT_RATIO_MAX) {
                return String.format("amount-ratio-out-of-range:%.4f", ratio);
            }
        }
        return null;
    }

    /** 源成交量 → canonical 成交量（唯一换算点；target 单位由 {@link Canonical#volumeUnitFor} 决定）。 */
    static long toCanonicalVolume(String code, VolumeUnit nativeUnit, long volume) {
        if (nativeUnit == VolumeUnit.CANONICAL) return volume;
        VolumeUnit target = Canonical.volumeUnitFor(code);
        if (nativeUnit == target) return volume;
        if (nativeUnit == VolumeUnit.LOTS && target == VolumeUnit.SHARES) {
            return volume * Canonical.SHARES_PER_LOT;      // 东财 688：手 → 股
        }
        if (nativeUnit == VolumeUnit.SHARES && target == VolumeUnit.LOTS) {
            return Math.round(volume / (double) Canonical.SHARES_PER_LOT);  // 新浪非 688：股 → 手
        }
        return volume;
    }

    private static BigDecimal toCanonicalAmount(AmountUnit unit, BigDecimal amount) {
        if (amount == null) return BigDecimal.ZERO;
        return switch (unit) {
            case WAN_YUAN -> amount.multiply(BigDecimal.valueOf(10_000L));
            // NONE = 源不提供成交额，但写库前 mergeAmounts 可能已带上库内旧值——
            // 保留并参与校验，不能清零（否则会把历史成交额抹掉）
            default -> amount;
        };
    }

    private static KLineBar canonicalBar(String code, SourceSpec spec, KLineBar b) {
        long volume = toCanonicalVolume(code, spec.volumeUnit(), b.volume());
        BigDecimal amount = toCanonicalAmount(spec.amountUnit(), b.amount());
        return new CanonicalBar(b.date(), b.open(), b.high(), b.low(), b.close(), volume, amount);
    }

    /** canonical 根（NONE 口径；价格 2 位小数由源保证）。 */
    public record CanonicalBar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                               BigDecimal close, long volume, BigDecimal amount)
        implements KLineBar {
        @Override public BigDecimal amount() { return amount; }
        @Override public String adjust() { return "NONE"; }
    }
}
