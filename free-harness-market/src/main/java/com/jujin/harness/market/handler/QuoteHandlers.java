package com.jujin.harness.market.handler;
import static com.jujin.harness.market.DataUtils.intParam;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.ability.ScreenAbility;
import com.jujin.harness.market.indicator.IndicatorService;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.KLineStore;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;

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
        private final KLineStore repo;
        public CnKLine(@Inject KLineStore repo) { this.repo = repo; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int bars = intParam(ctx, "bars", 250);
            String adj = queryParam(ctx, "adjust");
            // 审计 2026-11-18 P2-1：bars 语义 = K 线根数（不是自然日）——旧实现
            // minusDays(bars) 只有 ~68% 是交易日，bars=250 实得 ~170 根。放宽自然日
            // 窗口（×2 覆盖节假日/长假）后按交易日裁到 bars 根。
            var today = LocalDate.now(TimeUtils.CN_ZONE);
            try {
                var all = repo.query(code, today.minusDays((long) bars * 2), today,
                    adj != null && !adj.isBlank() ? adj : KLineStore.ADJUST_QFQ); // V2 默认前复权
                var trimmed = all.size() > bars
                    ? all.subList(all.size() - bars, all.size()) : all;
                ctx.sendJson(200, trimmed);
            } catch (KLineStore.FactorCoverageException e) {
                ctx.sendJson(503, Map.of("error", e.getMessage(),
                    "condition", "factor_coverage"));
            } catch (KLineStore.AdjustmentMismatchException e) {
                ctx.sendJson(409, Map.of("error", e.getMessage(),
                    "condition", "adjust_mismatch"));
            }
        }
    }

    public static final class CnIndicator implements RouteHandler {
        private final KLineStore repo;
        public CnIndicator(@Inject KLineStore repo) { this.repo = repo; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            int days = intParam(ctx, "days", 120);
            try {
                var bars = repo.query(code, com.jujin.harness.market.TimeUtils.nowCn().minusDays(days),
                    com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_QFQ); // V2
                ctx.sendJson(200, IndicatorService.compute(pathVar(ctx, "name"), bars));
            } catch (KLineStore.FactorCoverageException e) {
                ctx.sendJson(503, Map.of("error", e.getMessage(),
                    "condition", "factor_coverage"));
            } catch (KLineStore.AdjustmentMismatchException e) {
                ctx.sendJson(409, Map.of("error", e.getMessage(),
                    "condition", "adjust_mismatch"));
            }
        }
    }

    /**
     * {@code GET /api/screen} — 全市场筛选（**本地日线计算，不拉实时快照**）。
     *
     * <p>2026-11-21 实机：旧实现先 {@code snapshotBatch(5533)} 再筛选，恢复期限速下
     * 90 秒不返回。现与 agent 的 {@code screen_stocks} 工具同一套本地计算
     * （{@link ScreenAbility#screenJson}），毫秒~秒级；本地无日线只回 {@code matched:0} + note，
     * 不再回落实时快照。
     *
     * <p>查询参数：{@code criteria}（默认 maGoldenCross）、{@code days}、
     * {@code minPct}/{@code maxPct}（gain）、{@code ratio}（volumeSurge）、
     * {@code limit}（默认 20，钳 1–200）。
     */
    public static final class Screen implements RouteHandler {
        private final ScreenAbility screenAbility;
        public Screen(@Inject ScreenAbility screenAbility) { this.screenAbility = screenAbility; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String criteria = queryParam(ctx, "criteria", "maGoldenCross");
            var result = screenAbility.screenJson(criteria,
                intOrNull(ctx, "days"), doubleOrNull(ctx, "minPct"), doubleOrNull(ctx, "maxPct"),
                doubleOrNull(ctx, "ratio"), intOrNull(ctx, "limit"));
            if (result == null) {
                ctx.sendJson(400, Map.of("error", ScreenAbility.unsupportedMessage(criteria)));
                return;
            }
            ctx.sendJson(200, result);
        }

        private static Integer intOrNull(HttpExchange ctx, String name) {
            String v = queryParam(ctx, name);
            if (v == null || v.isBlank()) return null;
            try { return Integer.parseInt(v.strip()); } catch (NumberFormatException e) { return null; }
        }

        private static Double doubleOrNull(HttpExchange ctx, String name) {
            String v = queryParam(ctx, name);
            if (v == null || v.isBlank()) return null;
            try { return Double.parseDouble(v.strip()); } catch (NumberFormatException e) { return null; }
        }
    }
}
