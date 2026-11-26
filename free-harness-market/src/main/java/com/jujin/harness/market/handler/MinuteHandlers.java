package com.jujin.harness.market.handler;

import static com.jujin.harness.market.DataUtils.intParam;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.minute.MinuteBar;
import com.jujin.harness.market.minute.MinuteIngestService;
import com.jujin.harness.market.minute.MinutePeriod;
import com.jujin.harness.market.minute.MinuteStore;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分钟线运维/诊断接口。
 *
 * <ul>
 *   <li>{@code GET  /api/minute/{code}} — 读取本地某日分钟线（默认最新已存日）</li>
 *   <li>{@code GET  /api/minute/{code}/coverage} — 已落盘交易日与覆盖统计</li>
 *   <li>{@code POST /api/minute/{code}/fetch} — 拉取最近窗口并落盘（运维动作）</li>
 * </ul>
 *
 * <p>读接口不触网；只有显式 POST fetch 才请求腾讯。分钟线仅作事后校验/诊断佐证，
 * 不参与回测与评分。
 */
public final class MinuteHandlers {

    private MinuteHandlers() {}

    public static final class MinuteBars implements RouteHandler {
        private final MinuteIngestService svc;
        public MinuteBars(@Inject MinuteIngestService svc) { this.svc = svc; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = TickerNormalizer.normalize(pathVar(ctx, "code"));
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "invalid code"));
                return;
            }
            MinutePeriod period = periodOr400(ctx);
            if (period == null) return;
            String rawDate = queryParam(ctx, "date");
            LocalDate date;
            if (rawDate != null && !rawDate.isBlank()) {
                try {
                    date = LocalDate.parse(rawDate.trim());
                } catch (Exception e) {
                    ctx.sendJson(400, Map.of("error", "date 需为 YYYY-MM-DD"));
                    return;
                }
            } else {
                var days = svc.dates(code, period);
                date = days.isEmpty() ? null : days.get(days.size() - 1);
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("code", code);
            out.put("period", period.key());
            out.put("date", date != null ? date.toString() : null);
            out.put("bars", date != null ? toMaps(svc.load(code, period, date)) : List.of());
            if (date == null) {
                out.put("note", "本地暂无分钟线；POST /api/minute/" + code + "/fetch?period="
                    + period.key() + " 拉取最近窗口");
            }
            ctx.sendJson(200, out);
        }
    }

    public static final class Coverage implements RouteHandler {
        private final MinuteIngestService svc;
        private final MinuteStore store;
        public Coverage(@Inject MinuteIngestService svc, @Inject MinuteStore store) {
            this.svc = svc;
            this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = TickerNormalizer.normalize(pathVar(ctx, "code"));
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "invalid code"));
                return;
            }
            MinutePeriod period = periodOr400(ctx);
            if (period == null) return;
            var days = svc.dates(code, period);
            var out = new LinkedHashMap<String, Object>();
            out.put("code", code);
            out.put("period", period.key());
            out.put("enabled", store.enabled());
            out.put("days", days.size());
            out.put("first", days.isEmpty() ? null : days.get(0).toString());
            out.put("last", days.isEmpty() ? null : days.get(days.size() - 1).toString());
            out.put("dates", days.stream().map(LocalDate::toString).toList());
            ctx.sendJson(200, out);
        }
    }

    public static final class Fetch implements RouteHandler {
        private final MinuteIngestService svc;
        public Fetch(@Inject MinuteIngestService svc) { this.svc = svc; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = TickerNormalizer.normalize(pathVar(ctx, "code"));
            if (code.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "invalid code"));
                return;
            }
            MinutePeriod period = periodOr400(ctx);
            if (period == null) return;
            int count = intParam(ctx, "count", 640);
            try {
                var result = svc.ingest(code, period, count);
                ctx.sendJson(200, result.toMap());
            } catch (IOException e) {
                // 源端不可用 ≠ 无数据：明确 502，避免调用方把失败当"该股没有分钟线"
                ctx.sendJson(502, Map.of("error", "分钟线数据源不可用",
                    "detail", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }
    }

    private static MinutePeriod periodOr400(HttpExchange ctx) throws IOException {
        String raw = queryParam(ctx, "period");
        if (raw == null || raw.isBlank()) return MinutePeriod.defaultPeriod();
        MinutePeriod p = MinutePeriod.parse(raw);
        if (p == null) {
            ctx.sendJson(400, Map.of("error", "period 支持 1m/5m/15m/30m/60m"));
        }
        return p;
    }

    private static List<Map<String, Object>> toMaps(List<MinuteBar> bars) {
        var out = new ArrayList<Map<String, Object>>(bars.size());
        for (MinuteBar b : bars) {
            var m = new LinkedHashMap<String, Object>();
            m.put("t", String.format("%02d:%02d", b.time().getHour(), b.time().getMinute()));
            m.put("o", b.open());
            m.put("h", b.high());
            m.put("l", b.low());
            m.put("c", b.close());
            m.put("v", b.volume());
            m.put("to", b.turnoverPct());
            out.add(m);
        }
        return out;
    }
}
