package com.jujin.harness.market.handler;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.intParam;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.service.SectorAccelerationService;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/** 板块面路由：板块趋势 / 板块加速。 */
public final class SectorHandlers {

    private SectorHandlers() {}

    public static final class SectorTrend implements RouteHandler {
        private final SectorCache cache;
        public SectorTrend(@Inject SectorCache cache) { this.cache = cache; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                String source = queryParam(ctx, "source", "eastmoney");
                String type = queryParam(ctx, "type", "concept");
                int topN = intParam(ctx, "topN", 10);
                // Support explicit from/to or fall back to days window
                String fromStr = queryParam(ctx, "from", null);
                String toStr = queryParam(ctx, "to", null);
                LocalDate to, from;
                if (toStr != null) {
                    to = LocalDate.parse(toStr);
                    from = fromStr != null ? LocalDate.parse(fromStr) : to.minusDays(30);
                } else {
                    to = com.jujin.harness.market.TimeUtils.nowCn();
                    from = to.minusDays(intParam(ctx, "days", 30));
                }
                var data = cache.query(source, type, from, to);
                var hot = SectorCache.findHottest(data, topN);
                var result = new LinkedHashMap<String, Object>();
                result.put("source", source);
                result.put("type", type);
                result.put("days", data.stream().map(d -> Map.of(
                    "date", d.date().toString(),
                    "sectors", d.sectors().stream().limit(topN)
                        .map(s -> Map.of("name", s.name(), "changePct", s.changePct(),
                            "stockCount", s.stockCount(), "leader", s.leader() != null ? s.leader() : ""))
                        .toList()
                )).toList());
                result.put("hottest", hot.stream()
                    .map(h -> Map.of("name", h.name(), "heat", h.heat(),
                        "appearanceDays", h.appearanceDays(), "avgChangePct", h.avgChangePct()))
                    .toList());
                ctx.sendJson(200, result);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }

    public static final class SectorAcceleration implements RouteHandler {
        private final SectorAccelerationService service;
        public SectorAcceleration(@Inject SectorAccelerationService service) { this.service = service; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                String source = queryParam(ctx, "source", "eastmoney");
                String type = queryParam(ctx, "type", "concept");
                int days = intParam(ctx, "days", 7);
                int topN = intParam(ctx, "topN", 20);
                var data = service.analyze(source, type, days, topN);
                var result = new LinkedHashMap<String, Object>();
                result.put("source", source);
                result.put("type", type);
                result.put("days", days);
                result.put("entries", data);
                ctx.sendJson(200, result);
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }
}
