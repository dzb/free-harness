package com.jujin.harness.app.backtest.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.app.backtest.MultiBacktestService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 多策略回测 — 异步 job，先构建评分日期并集面板，再逐策略运行。 */
public final class MultiBacktestHandlers {

    private MultiBacktestHandlers() {}

    /** POST /api/backtest/multi?strategies=aigu,value,garp,momentum&start=&end=&capital= */
    public static final class Submit implements RouteHandler {
        private final MultiBacktestService service;
        public Submit(@Inject MultiBacktestService service) { this.service = service; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var p = new LinkedHashMap<String, Object>();
            var keys = List.of("strategies", "strategySpecIds", "strategy", "start", "end",
                "capital", "warmupDays", "maxDrawdown", "trailingStop", "reentryConfirmDays",
                "bearExitConfirmDays", "heldDailyScoring", "weeklyTrendConfirm", "baseLots",
                "addProfit", "addInterval", "addMax", "firstAddPct", "stopLoss", "trailing",
                "trailingExit", "fullExitBelow", "wideStop",
                "profileId", "profileFingerprint", "params", "strategySpecId");
            for (String k : keys) {
                var vals = ctx.queryParams(k);
                if (vals != null && !vals.isEmpty()) {
                    // 重复 query 参数取最后一个（与常见覆盖语义一致）
                    p.put(k, vals.get(vals.size() - 1));
                }
            }
            // 兼容 JSON body 传参（query 优先/body 补齐）
            String bodyText = ctx.bodyText();
            if (bodyText != null && !bodyText.isBlank()) {
                com.jujin.freeway.commons.json.JsonObject body;
                try {
                    body = com.jujin.freeway.commons.json.JsonUtils.parseObject(bodyText);
                } catch (RuntimeException e) {
                    ctx.sendJson(400, Map.of("error", "JSON body 非法"));
                    return;
                }
                if (body == null) {
                    ctx.sendJson(400, Map.of("error", "JSON body 必须为对象"));
                    return;
                }
                for (String k : keys) {
                    if (!p.containsKey(k) && body.get(k) != null) p.put(k, body.get(k));
                }
            }
            try {
                var job = service.submit(p);
                ctx.sendJson(202, job.toJson());
            } catch (IllegalArgumentException bad) {
                ctx.sendJson(400, Map.of("error", bad.getMessage()));
            } catch (IllegalStateException busy) {
                ctx.sendJson(409, Map.of("error", busy.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }
    }

    /** GET /api/backtest/multi/{id} — job 状态与逐策略结果。 */
    public static final class Status implements RouteHandler {
        private final MultiBacktestService service;
        public Status(@Inject MultiBacktestService service) { this.service = service; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = ctx.pathVar("id", String.class).orElse(null);
            if (id == null) {
                ctx.sendJson(400, Map.of("error", "id 必填"));
                return;
            }
            var job = service.get(id);
            if (job == null) ctx.sendJson(404, Map.of("error", "job not found: " + id));
            else ctx.sendJson(200, job.toJson());
        }
    }
}
