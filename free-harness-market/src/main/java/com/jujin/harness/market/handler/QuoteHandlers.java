package com.jujin.harness.market.handler;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.indicator.IndicatorService;
import com.jujin.harness.market.screener.StockScreener;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.KlineStore;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import static com.jujin.harness.market.DataUtils.intParam;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * 行情面路由：快照 / 批量 / K线 / 指标 / 筛选。
 * Each handler is a RouteHandler inner class with {@code @Inject} constructor.
 */
public final class QuoteHandlers {

    private QuoteHandlers() {}

    public static final class CnQuote implements RouteHandler {
        private final QuoteService svc;
        public CnQuote(@Inject QuoteService svc) { this.svc = svc; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, svc.snapshot(pathVar(ctx, "code")));
        }
    }

    public static final class CnBatchQuote implements RouteHandler {
        private final QuoteService svc;
        public CnBatchQuote(@Inject QuoteService svc) { this.svc = svc; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                ctx.sendJson(400, Map.of("error", "codes required")); return;
            }
            ctx.sendJson(200, svc.snapshotBatch(Arrays.asList(raw.split(","))));
        }
    }

    public static final class CnKLine implements RouteHandler {
        private final KlineStore repo;
        public CnKLine(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int bars = intParam(ctx, "bars", 250);
            String adj = queryParam(ctx, "adjust");
            ctx.sendJson(200, repo.query(code,
                LocalDate.now().minusDays(bars), LocalDate.now(),
                adj != null && !adj.isBlank() ? adj : KlineStore.ADJUST_QFQ)); // V2 默认前复权
        }
    }

    public static final class CnIndicator implements RouteHandler {
        private final KlineStore repo;
        public CnIndicator(@Inject KlineStore repo) { this.repo = repo; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int days = intParam(ctx, "days", 120);
            var bars = repo.query(code, LocalDate.now().minusDays(days), LocalDate.now(),
                KlineStore.ADJUST_QFQ); // V2
            ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), bars));
        }
    }

    public static final class Screen implements RouteHandler {
        private final QuoteService svc;
        private final AccountStore accounts;
        private final StockScreener screener;
        public Screen(@Inject QuoteService svc, @Inject AccountStore accounts,
                      @Inject("maGoldenCross") StockScreener screener) {
            this.svc = svc; this.accounts = accounts; this.screener = screener;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var quotes = svc.snapshotBatch(new ArrayList<>(accounts.universe()));
            ctx.sendJson(200, screener.screen(new ArrayList<>(quotes.values())));
        }
    }
}
