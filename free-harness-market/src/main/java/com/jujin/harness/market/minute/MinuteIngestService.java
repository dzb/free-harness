package com.jujin.harness.market.minute;

import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 分钟线采集服务 — 拉取最近 N 根 → 按日合并落盘。
 *
 * <p>只做「最近窗口」：腾讯单次上限 {@value
 * com.jujin.harness.market.client.TencentMinuteClient#MAX_COUNT} 根，
 * 没有历史分页接口。要覆盖更早日期只能等未来接入分时归档源。
 */
public final class MinuteIngestService {

    private final MinuteSource source;
    private final MinuteStore store;

    /** 一次采集的结果（HTTP/运维回执）。 */
    public record Result(
        String code,
        String period,
        int bars,
        int days,
        LocalDate first,
        LocalDate last,
        boolean stored
    ) {
        public Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", code);
            m.put("period", period);
            m.put("bars", bars);
            m.put("days", days);
            m.put("first", first != null ? first.toString() : null);
            m.put("last", last != null ? last.toString() : null);
            m.put("stored", stored);
            return m;
        }
    }

    @Inject
    public MinuteIngestService(MinuteSource source, MinuteStore store) {
        this.source = source;
        this.store = store;
    }

    /**
     * 拉取并落盘。
     *
     * @throws IOException 源端不可用（不得当成"无数据"）
     */
    public Result ingest(String code, MinutePeriod period, int count) throws IOException {
        MinutePeriod p = period != null ? period : MinutePeriod.defaultPeriod();
        List<MinuteBar> bars = source.fetch(code, p, count);
        int days = 0;
        LocalDate first = null;
        LocalDate last = null;
        boolean stored = false;
        if (bars != null && !bars.isEmpty()) {
            var dates = new TreeSet<LocalDate>();
            for (MinuteBar b : bars) {
                if (b != null && b.date() != null) dates.add(b.date());
            }
            days = dates.size();
            first = dates.isEmpty() ? null : dates.first();
            last = dates.isEmpty() ? null : dates.last();
            stored = store.save(code, p, bars) > 0;
        }
        return new Result(normalizeCode(code), p.key(),
            bars != null ? bars.size() : 0, days, first, last, stored);
    }

    public List<MinuteBar> load(String code, MinutePeriod period, LocalDate date) {
        return store.load(code, period != null ? period : MinutePeriod.defaultPeriod(), date);
    }

    public List<LocalDate> dates(String code, MinutePeriod period) {
        return store.dates(code, period != null ? period : MinutePeriod.defaultPeriod());
    }

    public MinuteStore store() { return store; }

    private static String normalizeCode(String code) {
        return com.jujin.harness.market.TickerNormalizer.normalize(code);
    }
}
