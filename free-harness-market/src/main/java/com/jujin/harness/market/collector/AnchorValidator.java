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

    /** 尾日盘中快照的 reason 前缀（{@code ok-intraday-tail:<date>}）——调用方据此把尾日一并覆盖修正。 */
    public static final String OK_INTRADAY_TAIL_PREFIX = "ok-intraday-tail:";

    /**
     * 严格校验（默认）：重叠区任一天不一致都拒绝。回填窗口（{@code [w.from()-60d, w.to()]}）
     * 的尾日是**历史中间某天**、不是库内最新日线，不存在"盘中快照尾"，必须严格。
     *
     * @param dbBars   库内重叠区（NONE 口径）
     * @param sinaBars 候选 bars（volume 已换算为手）
     */
    public static Verdict validate(List<KLineBar> dbBars, List<KLineBar> sinaBars) {
        return validate(dbBars, sinaBars, false);
    }

    /**
     * 第二锚点专用（{@code fallbackToSinaRaw}）：{@code dbBars} 的最后一天 = 库内最新日线，
     * 允许「盘中快照尾」放宽。
     *
     * <p><b>为什么放宽</b>（2026-11-21 实测 000915）：库内最后一根常是**盘中快照**——那天进程
     * 在盘中跑过采集，把当时一刻的价格写成了日线，收盘后没再采过。它与真实收盘值（open/high
     * 往往一致，low/close/量是当时值）天然对不上；按普通不一致拒绝的话，这些票既补不上后续
     * 缺口，也永远修不好尾日那根。所以这里：不匹配**全部落在库内最后一个交易日**时视为盘中
     * 快照尾 → 放行（新浪收盘值覆盖快照 = 修正而非污染）。只要有一天不匹配早于尾日，仍是
     * 真锚点不一致/复权口径不同 → 拒绝。逐日阈值（OHLC 0.1% + 量纲 ±1%）不放宽。
     */
    public static Verdict validateAllowIntradayTail(List<KLineBar> dbBars, List<KLineBar> sinaBars) {
        return validate(dbBars, sinaBars, true);
    }

    private static Verdict validate(List<KLineBar> dbBars, List<KLineBar> sinaBars,
                                    boolean allowIntradayTail) {
        if (dbBars == null || dbBars.isEmpty() || sinaBars == null || sinaBars.isEmpty())
            return Verdict.OK_NO_OVERLAP;
        Map<LocalDate, KLineBar> db = new HashMap<>();
        LocalDate lastDbDate = null;
        for (KLineBar b : dbBars) {
            db.put(b.date(), b);
            if (lastDbDate == null || b.date().isAfter(lastDbDate)) lastDbDate = b.date();
        }

        int checked = 0;
        String firstMismatch = null;      // 按 sinaBars 顺序（升序）的第一处不一致
        boolean mismatchBeforeTail = false;
        for (KLineBar s : sinaBars) {
            KLineBar d = db.get(s.date());
            if (d == null) continue;
            checked++;
            String why = mismatchReason(s, d);
            if (why == null) continue;
            if (firstMismatch == null) firstMismatch = why;
            if (!s.date().equals(lastDbDate)) mismatchBeforeTail = true;
        }
        if (checked == 0) return Verdict.OK_NO_OVERLAP;
        if (firstMismatch == null) return new Verdict(true, checked, "ok");
        // 全部不一致都在库内最后一天 → 盘中快照尾，放行（仅第二锚点路径启用）
        if (allowIntradayTail && !mismatchBeforeTail)
            return new Verdict(true, checked, OK_INTRADAY_TAIL_PREFIX + lastDbDate);
        return new Verdict(false, checked, firstMismatch);
    }

    /** 单日不一致的原因串（{@code price-mismatch:<date>} / {@code volume-mismatch:<date>}）；一致返回 null。 */
    private static String mismatchReason(KLineBar s, KLineBar d) {
        if (!closeEnough(s.open(), d.open()) || !closeEnough(s.high(), d.high())
                || !closeEnough(s.low(), d.low()) || !closeEnough(s.close(), d.close()))
            return "price-mismatch:" + s.date();
        // 量纲：库内按手，新浪原始按股——换算后 ±max(1, 1%) 吻合
        long expected = Math.round(s.volume());
        long tolerance = Math.max(1, Math.round(d.volume() * 0.01));
        if (Math.abs(expected - d.volume()) > tolerance)
            return "volume-mismatch:" + s.date();
        return null;
    }

    private static boolean closeEnough(BigDecimal a, BigDecimal b) {
        if (a == null || b == null || b.signum() == 0) return false;
        return a.subtract(b).abs().divide(b.abs(), java.math.MathContext.DECIMAL64)
            .doubleValue() < PRICE_TOLERANCE;
    }
}
