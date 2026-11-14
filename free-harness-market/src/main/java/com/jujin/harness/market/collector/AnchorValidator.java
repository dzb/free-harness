package com.jujin.harness.market.collector;

import com.jujin.harness.market.KLineBar;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 第二锚点降级的重叠区校验（新浪 raw 写入前的锚点一致性闸）。
 *
 * <p>原理：raw 价格是市场成交真值（与源无关），factor 表独立维护——替代源的
 * raw 只要与库内重叠区一致（OHLC &lt; 0.1%、量纲 手 vs 股 换算吻合），写入
 * NONE 口径就不破坏锚点链。校验不过 → 该股跳过（留待主源恢复），宁缺勿污染。
 *
 * <p>与新浪补数脚本（backfill_cn_kline_sina.py）同一条校验规则的 Java 侧收口。
 */
public final class AnchorValidator {

    private AnchorValidator() {}

    public record Verdict(boolean ok, int overlapDays, String reason) {
        public static final Verdict OK_NO_OVERLAP = new Verdict(true, 0, "no-overlap");
    }

    private static final double PRICE_TOLERANCE = 0.001;   // 0.1%

    /**
     * @param dbBars   库内重叠区（该股最近 N 天，NONE 口径）
     * @param sinaBars 新浪返回的候选 bars（volume 已换算为手）
     */
    public static Verdict validate(List<KLineBar> dbBars, List<KLineBar> sinaBars) {
        if (dbBars == null || dbBars.isEmpty() || sinaBars == null || sinaBars.isEmpty())
            return Verdict.OK_NO_OVERLAP;
        Map<LocalDate, KLineBar> db = new HashMap<>();
        for (KLineBar b : dbBars) db.put(b.date(), b);

        int checked = 0;
        for (KLineBar s : sinaBars) {
            KLineBar d = db.get(s.date());
            if (d == null) continue;
            checked++;
            if (!closeEnough(s.open(), d.open()) || !closeEnough(s.high(), d.high())
                    || !closeEnough(s.low(), d.low()) || !closeEnough(s.close(), d.close()))
                return new Verdict(false, checked, "price-mismatch:" + s.date());
            // 量纲：库内按手，新浪原始按股——换算后 ±max(1, 1%) 吻合
            long expected = Math.round(s.volume());
            long tolerance = Math.max(1, Math.round(d.volume() * 0.01));
            if (Math.abs(expected - d.volume()) > tolerance)
                return new Verdict(false, checked, "volume-mismatch:" + s.date());
        }
        if (checked == 0) return Verdict.OK_NO_OVERLAP;
        return new Verdict(true, checked, "ok");
    }

    private static boolean closeEnough(BigDecimal a, BigDecimal b) {
        if (a == null || b == null || b.signum() == 0) return false;
        return a.subtract(b).abs().divide(b.abs(), java.math.MathContext.DECIMAL64)
            .doubleValue() < PRICE_TOLERANCE;
    }
}
